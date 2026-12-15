# Microservices split by quality-attribute driver, integrity boundary inside sales

English | [Tiếng Việt](0002-microservices-split-by-quality-attribute.vi.md)

The system is split into services by the quality attribute that drives each one. Every write that contends for
a Seat stays inside one service and one database. Phase 2 is a rewrite on the structure of `se-phase-01`; the
baseline stays at tag `phase-01-baseline`.

| Service | Role |
|---|---|
| gateway | Nginx: routing, load balancing over N instances, gzip, 1 s micro-cache and ETag/304 for catalogue GETs, passive health checks, retries for GET only, `limit_req` per IP on register and Waiting Room join |
| identity | Register, login, tokens. Its own process and cpuset are the bulkhead for BCrypt login |
| sales | Owns every write: Event, Seat, Order (with its Hold), Ticket, Seat Cap, admin API. The database is the arbiter (ADR 0003) |
| catalogue | Read side only: event list, search and Seat Map built from sales events (ADR 0004). No write API |
| waiting-room | Waiting Room and Admission for Gated Events; a limited number of places per client address per Event (one by default) |
| payment-stub | Payment provider stub with configurable latency and failure rate |

- **PostgreSQL:** one instance holds one schema each for sales, identity and catalogue. Each logs in as its own role, and
  a service reads another's data only through its API or events.
- **Redis:** shared ephemeral state only (Waiting Room, rate-limit counters). No business data, no cache, no
  Seat locks.
- **Code:** each service except payment-stub is hexagonal, with a framework-free domain core that ArchUnit guards.
  The Maven multi-module monorepo has one module per service plus `common-security` and `events`.
- **CPU:** every container in Docker Compose runs on its own `cpuset`.

## Considered Options

- **Modular monolith**: rejected. Login (BCrypt), browse and the hot-sale write path need different scaling
  and isolation. In one process a login storm takes CPU from `book`, and the login bulkhead target needs a
  separate process and cpuset. Login was phase 1's first bottleneck: 20 logins/s on Kaggle
  (`docs/phase-1-verification.md`), 60 it/s on the homelab (ADR 0005).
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
- The default topology has one PostgreSQL, one Redis, one Kafka broker and one gateway: each is a single point of
  failure, and the services only degrade in a controlled way when one goes. ADR 0007 adds an opt-in overlay that
  replicates PostgreSQL, Redis and Kafka; the measured numbers stay those of the default topology.
- A new endpoint is reachable only once its route is added to `gateway/nginx.conf`, and a new
  service needs its own schema, role and cpuset variable.
- payment-stub is a test stand-in for the payment provider, not part of the product: it is
  exempt from the hexagonal split and has no domain core, schema or ArchUnit rule.
- The Waiting Room limits places per client address (#18, `docs/fairness-bot-share.md`): a bot client running
  many accounts from one address gets one place, not one per account.
  - People behind one address (a household, carrier NAT) share that place too.
  - A bot spread over many addresses is not stopped.
  - Load tests from one address set `WAITING_ROOM_PLACES_PER_ADDRESS=0`.
- Access tokens are signed by identity with an asymmetric key and verified locally in each
  service through `common-security`, so no request calls identity on the hot path.
- The split makes writes dearer: at 200 it/s, `book` uses 275% of a core across the Java services, against 94%
  for the baseline, and a paid Order takes about 6 commits instead of 3. Reads get cheaper: `browse` at
  400 it/s uses 20% against 422% and more ("Cost of the split" in `docs/improvement-report.md`).

## Results

**Baseline**, homelab session 1 (#40, ADR 0005): `phase-01-baseline`, one backend instance on cpuset 0-8,
PostgreSQL on 9-12, data in `results/`.

**Phase 2**, final session (#43, ADR 0005): two sales instances, data in `results/2026-12-06-*`, measured at
`5384cd7` (a few runs at `3323b8c` or `b8be15c`). The services are split over `sut`'s CPUs:

| CPUs | Containers |
| --- | --- |
| 0 | gateway |
| 1 | identity |
| 2 | Waiting Room, Redis, payment stub |
| 3 | catalogue, Kafka |
| 4-8 | sales |
| 9-12 | PostgreSQL |

"None" means the first step already broke.

| Stepped run | Baseline ceiling (it/s) | Phase 2 ceilings by run (it/s) |
| --- | --- | --- |
| `browse` | 400 | 800, none, none, none (runs 2 to 4 dropped iterations at 50) |
| `book` | 300 | 150, none, none (5.8% and 6.2% errors at 50 in runs 2 and 3) |
| `contention` | 1,600 (runs: 2,400, 1,600, 1,600; ADR 0005 takes the lowest) | 1,200, 1,200 |
| `login` | 60 | none, none (p95 634 and 255 ms at 10) |
| `book`, `synchronous_commit = on` | 30 | none (p95 484 ms at 10) |

- **Disk stalls decide the `book` ceilings.** PostgreSQL's timed checkpoint stalls the homelab's HDD RAID1 for
  seconds. The baseline queues through the stall. Phase 2 fails fast (500 ms connection wait, 200 ms
  `lock_timeout`, then the database breaker), so the stall becomes a burst of 503s and breaks the step it lands
  in. The spread between runs follows when the checkpoint fell (ADR 0005).
- **`login` is bound by identity's one CPU** (BCrypt at 106 to 109% of a core at 10 it/s); the baseline's
  backend had nine. The split isolates BCrypt from the hot sale at the cost of login capacity.
- **The scaling curve shows no trend.** With 1, 2 and 4 sales instances in the same five CPUs, `book` held 100,
  150 and 150 it/s and `browse` 75, 800 and 75 it/s, one run each. The two-instance values are the best of the
  runs above, whose other runs held no step. The differences lie inside the disk-stall noise.
- **Kill one sales instance** (#41): 5.7% of requests failed in the fault against the 1% target, recovered 6 s
  after the kill. Most of the failures are 391 claims that got 503 while the surviving instance's database breaker
  was open for about 3 s.
