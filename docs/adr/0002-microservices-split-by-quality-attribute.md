# Microservices split by quality-attribute driver, integrity boundary inside sales

Phase 2 is a rewrite on the structure of `se-phase-01`; the baseline stays at tag
`phase-01-baseline`. The system is split into services by the quality attribute that drives
each one, and every write that contends for a Seat stays inside one service and one database:

| Service | Role |
|---|---|
| gateway | Nginx: routing, load balancing over N instances, gzip, 1 s micro-cache and ETag/304 for catalogue GETs, passive health checks, retries for GET only, `limit_req` per IP on register and Waiting Room join |
| identity | Register, login, tokens. Its own process and cpuset are the bulkhead for BCrypt login |
| sales | Owns every write: Event, Seat, Order (with its Hold), Ticket, Seat Cap, admin API. The database is the arbiter (ADR 0003) |
| catalogue | Read side only: event list, search and Seat Map built from sales events (ADR 0004). No write API |
| waiting-room | Waiting Room and Admission for Gated Events; a limited number of places per client address per Event (one by default) |
| payment-stub | Payment provider stub with configurable latency and failure rate |

One PostgreSQL holds one schema per service; each service logs in as its own role and reads
another's data only through its API or events. Redis holds shared ephemeral state only (Waiting
Room, rate-limit counters): no business data, no cache, no Seat locks. Each service is hexagonal,
with a framework-free domain core that ArchUnit guards, in a Maven multi-module monorepo with one
module per service plus `common-security` and `events`. Every container in Docker Compose runs
on its own `cpuset`.

## Considered Options

- **Modular monolith**: rejected. Login (BCrypt), browse and the hot-sale write path need
  different scaling and isolation. In one process a login storm takes CPU from `book`; login was
  phase 1's first bottleneck (20 logins/s), and the login bulkhead target needs a separate
  process and cpuset.
- **Space-based architecture** (in-memory data grid owns the Seats): rejected. Seat ownership
  would move out of PostgreSQL, and integrity outranks performance in our priority order.
- **A split that cuts through Seat contention** (separate Order and inventory services):
  rejected. It needs a saga or a distributed lock for every Order, which is the failure mode
  ADR 0003 avoids.
- **Spring Cloud Gateway**: rejected. An extra JVM on the hot path where Nginx does the same job.
- **Service mesh, sidecars, Kubernetes**: rejected. Overhead on one 14-vCPU VM, and
  deployability has no target.

## Consequences

- No cross-service transaction ever decides Seat ownership, so there is no saga and no
  distributed lock. The Seat Map seen by Customers is eventually consistent (ADR 0004).
- Stateless instances scale horizontally behind Nginx; the evaluation reports a scaling curve
  of 1, 2 and 4 instances within the same `sut` CPU budget as the baseline (ADR 0005).
- A new endpoint is reachable only once its route is added to `gateway/nginx.conf`, and a new
  service needs its own schema, role and cpuset variable.
- payment-stub is a test stand-in for the payment provider, not part of the product: it is
  exempt from the hexagonal split and has no domain core, schema or ArchUnit rule.
- The Waiting Room limits places per client address (#18, `docs/fairness-bot-share.md`): a bot client running
  many accounts from one address gets one place, not one per account. People behind one address (a household,
  carrier NAT) share that place too; a bot spread over many addresses is not stopped. Load tests from one address
  set `WAITING_ROOM_PLACES_PER_ADDRESS=0`.
- Access tokens are signed by identity with an asymmetric key and verified locally in each
  service through `common-security`, so no request calls identity on the hot path.

## Results

<!-- ponytail: the phase 2 half waits for the final session (#43); add it here. -->

**Baseline**, homelab session 1 (#40, ADR 0005): `phase-01-baseline`, one backend instance on cpuset 0-8,
PostgreSQL on 9-12, data in `results/`.

| Stepped run | Baseline ceiling (it/s) | Phase 2 |
| --- | --- | --- |
| `browse` | 400 | pending (#43) |
| `book` | 300 | pending (#43) |
| `contention` | 1,600 (runs: 2,400, 1,600, 1,600; ADR 0005 takes the lowest) | pending (#43) |
| `login` | 60 | pending (#43) |
| `book`, `synchronous_commit = on` | 30 | pending (#43) |

**Pending (#43).** Phase 2's ceilings in the same steps, the login bulkhead (login at 2x its ceiling keeps
`browse`/`book` p95 under SLO), the 1/2/4-instance scaling curve and the kill-one-instance fault, with the
per-service cpuset split. Owners: 14m6d4 (performance), strycks (availability).
