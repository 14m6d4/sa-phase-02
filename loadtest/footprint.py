#!/usr/bin/env python3
"""One-off, low-load measurement of what single requests cost (phase 1 findings P2 and P3):
the seat map's size on the wire, and SQL statements per request for the seat map,
GET /orders/my and GET /tickets/my. Needs pg_stat_statements preloaded (loadtest/compose.yml does it).

Usage:
  PSQL="docker compose exec -T postgres psql -U ticket -d ticket" python3 loadtest/footprint.py
Options: --base-url (default http://localhost:8080), --requests per endpoint (default 20),
--out (default loadtest/results/footprint.json), --api v1 (baseline, after seed.sql) or v2 (phase 2, after
seed_v2.py; makes its own Event). Reruns reuse their purchases.

Statements the services run on their own (phase 2's outbox relay, sweeper and voider) are not the request's:
the queries seen in an idle window of IDLE_SECONDS are left out of the count, and listed in the output.
"""
import argparse
import gzip
import json
import os
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

CUSTOMER = ("loadtest-12000@loadtest.local", "loadtest-password")
ADMIN = ("loadtest-admin@loadtest.local", "loadtest-password")  # seed_v2.py's
FOOTPRINT_EVENT = "Loadtest Footprint"
IDLE_SECONDS = 3  # longer than the slowest background job's period (1 s)
ORDERS = 10  # one page of /orders/my and /tickets/my
# Statements that touch data; BEGIN, COMMIT, SET and the like are counted apart.
DATA_STATEMENT = r"^\s*(select|insert|update|delete|with)\M"


def psql(sql):
    command = os.environ.get("PSQL")
    if not command:
        raise SystemExit("set PSQL to a psql command line for the service's database")
    return subprocess.run(f"{command} -v ON_ERROR_STOP=1 -tA", shell=True, input=sql, text=True,
                          capture_output=True, check=True).stdout.strip()


class Api:
    def __init__(self, base_url):
        self.base = base_url.rstrip("/") + "/api/v1"
        self.token = None

    def call(self, method, path, body=None, headers=None):
        """(status, headers, raw body bytes) of one request, as sent on the wire."""
        headers = {**(headers or {})}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        data = None
        if body is not None:
            data, headers["Content-Type"] = json.dumps(body).encode(), "application/json"
        request = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=30) as r:
                return r.status, r.headers, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.headers, e.read()

    def json(self, method, path, body=None, expect=200):
        status, _, raw = self.call(method, path, body)
        if status != expect:
            raise SystemExit(f"{method} {path}: HTTP {status} {raw[:300]!r}")
        return json.loads(raw) if raw else None


def find_event(api, name, required=True):
    page = api.json("GET", f"/events?search={urllib.parse.quote(name)}&size=50")
    matches = [e for e in page["content"] if e["name"] == name]
    if len(matches) != 1:
        if not required and not matches:
            return None
        raise SystemExit(f"expected one event named {name}; was the seed run?")
    return matches[0]["id"]


def seats(api, event_id):
    return [seat for zone in api.json("GET", f"/events/{event_id}/seats") for seat in zone["seats"]]


def ensure_orders(api):
    """Gives the footprint Customer ORDERS paid orders, so both lists return a full page."""
    event_id = find_event(api, "Loadtest Footprint")
    paid = [s for s in seats(api, event_id) if s["status"] == "SOLD"]
    for seat in [s for s in seats(api, event_id) if s["status"] == "AVAILABLE"][:max(ORDERS - len(paid), 0)]:
        hold = api.json("POST", f"/events/{event_id}/seats/{seat['id']}/hold")
        order = api.json("POST", "/orders", {"holdId": hold["id"]}, expect=201)
        api.json("POST", f"/orders/{order['id']}/pay")


def ensure_orders_v2(api):
    """ensure_orders on the phase 2 API: an Order claims its Seat, then is paid. Creates the Event once."""
    event_id = find_event(api, FOOTPRINT_EVENT, required=False)
    if event_id is None:
        customer_token, api.token = api.token, None
        api.token = api.json("POST", "/auth/login", {"email": ADMIN[0], "password": ADMIN[1]})["accessToken"]
        start = time.time() + 30 * 86400
        iso = lambda t: time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(t))
        created = api.json("POST", "/admin/events", {
            "name": FOOTPRINT_EVENT, "venue": "Loadtest", "startsAt": iso(start), "endsAt": iso(start + 3600),
            "totalSeats": 2 * ORDERS, "maxSeatsPerUser": ORDERS}, expect=201)
        api.json("PATCH", f"/admin/events/{created['id']}", {"status": "ON_SALE"})
        api.token = customer_token
        for _ in range(60):  # catalogue learns of it through the outbox
            event_id = find_event(api, FOOTPRINT_EVENT, required=False)
            if event_id is not None:
                break
            time.sleep(1)
        else:
            raise SystemExit("catalogue never listed the footprint Event")
    paid = api.json("GET", f"/orders/my?status=PAID&size={ORDERS}")["totalElements"]
    for seat in [s for s in seats(api, event_id) if s["status"] == "AVAILABLE"][:max(ORDERS - paid, 0)]:
        order = api.json("POST", "/orders", {"eventId": event_id, "seatIds": [seat["id"]]}, expect=201)
        api.json("POST", f"/orders/{order['id']}/pay")


def background_queries():
    """The queries the services run with no request in flight."""
    psql("SELECT pg_stat_statements_reset();")
    time.sleep(IDLE_SECONDS)
    rows = psql("SELECT queryid, calls, left(regexp_replace(query, '\\s+', ' ', 'g'), 80) FROM pg_stat_statements "
                "WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database()) "
                "AND query NOT ILIKE '%pg_stat_statements%';")
    return {int(r.split("|")[0]): r.split("|", 2)[2] for r in rows.splitlines() if r}


def statements_per_request(api, path, requests, background):
    psql("SELECT pg_stat_statements_reset();")
    statuses = [api.call("GET", path)[0] for _ in range(requests)]
    excluded = ",".join(str(q) for q in background) or "0"
    total, data = psql("SELECT coalesce(sum(calls), 0), coalesce(sum(calls) FILTER (WHERE query ~* "
                       f"'{DATA_STATEMENT}'), 0) FROM pg_stat_statements "
                       "WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database()) "
                       f"AND query NOT ILIKE '%pg_stat_statements%' AND queryid NOT IN ({excluded});").split("|")
    return {"statuses": sorted(set(statuses)), "statements": int(total) / requests,
            "data_statements": int(data) / requests}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--requests", type=int, default=20)
    parser.add_argument("--out", default="loadtest/results/footprint.json")
    parser.add_argument("--api", choices=["v1", "v2"], default="v1")
    args = parser.parse_args()

    psql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements;")
    api = Api(args.base_url)
    browse_id = find_event(api, "Loadtest Browse 01")
    status, headers, raw = api.call("GET", f"/events/{browse_id}/seats", headers={"Accept-Encoding": "gzip"})
    encoding = headers.get("Content-Encoding") or "identity"
    decoded = gzip.decompress(raw) if encoding == "gzip" else raw
    seat_map = {"status": status, "seats": sum(len(z["seats"]) for z in json.loads(decoded)),
                "wire_bytes": len(raw), "json_bytes": len(decoded), "content_encoding": encoding,
                "etag": headers.get("ETag"), "cache_control": headers.get("Cache-Control")}

    api.token = api.json("POST", "/auth/login", {"email": CUSTOMER[0], "password": CUSTOMER[1]})["accessToken"]
    (ensure_orders_v2 if args.api == "v2" else ensure_orders)(api)
    background = background_queries()
    result = {"api": args.api, "seat_map": seat_map, "background_queries_excluded": sorted(background.values()),
              "sql_per_request": {
        path: statements_per_request(api, path, args.requests, background)
        for path in (f"/events/{browse_id}/seats", "/orders/my", "/tickets/my")}}

    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(result, indent=2))
    print(f"seat map: {seat_map['seats']} seats, {seat_map['wire_bytes']:,} bytes on the wire "
          f"({encoding}), {seat_map['json_bytes']:,} bytes of JSON, ETag {seat_map['etag']}, "
          f"Cache-Control {seat_map['cache_control']}")
    for path, cost in result["sql_per_request"].items():
        print(f"GET {path}: HTTP {cost['statuses']}, {cost['statements']:.1f} SQL statements per request "
              f"({cost['data_statements']:.1f} touching data)")


if __name__ == "__main__":
    main()
