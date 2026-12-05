#!/usr/bin/env python3
"""The load-test seed of seed.sql for phase 2 (#43): the same Customers and the same named Events, so the k6
scenarios find them by name on either version. Customers go straight into identity's table; Events go through
sales' admin API, so that the sales outbox carries them to catalogue, which serves GET /events and the Seat Maps.
Hot-sale Events are Gated Events (#38). Races and footprint make Events of their own (races.sh, footprint.py).

  python3 loadtest/seed_v2.py                      # a local stack: docker compose up -d --build --wait
  python3 loadtest/seed_v2.py --base-url http://<gateway>:8080 --psql '<command that runs psql as postgres>'

Not idempotent: run it once on a fresh stack. homelab.py calls seed() itself.
"""
import argparse
import datetime
import json
import subprocess
import time
import urllib.error
import urllib.request

PASSWORD_HASH = "$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi"  # loadtest-password
CUSTOMERS = 12000  # seed.sql's blocks: 1..2000 book and login, 2001..4000 contention, 4001..10000 hot sale
ADMIN = "loadtest-admin@loadtest.local"
CUSTOMERS_SQL = f"""
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-' || g || '@loadtest.local', '{PASSWORD_HASH}', 'Loadtest Customer ' || g
FROM generate_series(1, {CUSTOMERS}) AS g;
INSERT INTO identity.customers (email, password_hash, full_name, role)
VALUES ('{ADMIN}', '{PASSWORD_HASH}', 'Loadtest Admin', 'ADMIN');
"""


def events():
    """(name, seats, Seat Cap, Hold minutes, gated) of seed.sql's scenario Events; k6/lib/seed.js names them."""
    return ([(f"Loadtest Browse {n:02}", 1000, 2, 10, False) for n in range(1, 21)]
            + [(f"Loadtest Book {n:04}", 1000, 1000, 10, False) for n in range(1, 401)]
            + [(f"Loadtest Contention {n:02}", 10, 10, 10, False) for n in range(1, 21)]
            + [(f"Loadtest Hot Sale {n}", 5000, 4, 1, True) for n in range(1, 5)])


def request(method, url, body=None, token=None, timeout=60):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(body).encode() if body is not None else None
    with urllib.request.urlopen(urllib.request.Request(url, data, headers, method=method), timeout=timeout) as r:
        return json.load(r)


def login(base_url, email):
    return request("POST", f"{base_url}/api/v1/auth/login", {"email": email, "password": "loadtest-password"})["accessToken"]


def create(base_url, token, event):
    """Creates an Event as seed.sql would (in 30 days, ON_SALE); returns its id."""
    name, seats, cap, hold, gated = event
    starts = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0) + datetime.timedelta(days=30)
    body = {"name": name, "description": "Load-test event.", "category": "Loadtest", "venue": "Loadtest Arena",
            "city": "Hanoi", "startsAt": starts.isoformat().replace("+00:00", "Z"),
            "endsAt": (starts + datetime.timedelta(hours=3)).isoformat().replace("+00:00", "Z"),
            "totalSeats": seats, "maxSeatsPerUser": cap, "holdDurationMinutes": hold, "gated": gated}
    event_id = request("POST", f"{base_url}/api/v1/admin/events", body, token)["id"]
    request("PATCH", f"{base_url}/api/v1/admin/events/{event_id}", {"status": "ON_SALE"}, token)
    return event_id


def listed(base_url):
    """How many Loadtest Events catalogue lists."""
    try:
        return request("GET", f"{base_url}/api/v1/events?search=Loadtest&size=1", timeout=10)["totalElements"]
    except (OSError, ValueError, KeyError):
        return -1


def seed(base_url, psql, timeout=600, log=print):
    """psql(sql) runs SQL as the database superuser. Returns the ids of the Events, in events() order."""
    log(f"seeding {CUSTOMERS} Customers and an Admin")
    psql(CUSTOMERS_SQL)
    token = login(base_url, ADMIN)
    wanted = events()
    log(f"creating {len(wanted)} Events through the admin API")
    # One at a time: Events created in parallel can interleave their Seat ids, and book.js addresses an Event's
    # Seats as contiguous ids from its first.
    ids = [create(base_url, token, event) for event in wanted]
    deadline = time.time() + timeout
    while (count := listed(base_url)) < len(wanted):
        if time.time() > deadline:
            raise RuntimeError(f"catalogue lists {count} of {len(wanted)} Loadtest Events after {timeout} s")
        time.sleep(2)
    log(f"catalogue lists all {len(wanted)} Events")
    return ids


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base-url", default="http://localhost:8080", help="the gateway")
    parser.add_argument("--psql", default="docker compose exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 -q",
                        help="a shell command that runs psql as the superuser, reading SQL from stdin")
    options = parser.parse_args()

    def psql(sql):
        subprocess.run(options.psql, shell=True, input=sql, text=True, check=True)
    try:
        seed(options.base_url, psql)
    except urllib.error.HTTPError as e:
        raise SystemExit(f"{e.url}: HTTP {e.code} {e.read().decode()[:500]}")


if __name__ == "__main__":
    main()
