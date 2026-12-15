# Bot share in the hot sale (#42)

**Target (#10):** with 10% bot clients in the hot sale, bots get at most 15% of the Seats, with no Seat
Cap overrun. **Decision asked (#18):** pre-registration only if measured bots exceed 15%.

## Method

`loadtest/bots.sh` runs one hot sale of a Gated Event on the phase 2 stack (details in
`loadtest/README.md`):

- **People:** 30% join the Waiting Room at a random moment of the pre-sale window, and the rest arrive
  after the sale opens. They poll as `Retry-After` says and buy 1 or 2 random Seats among the first 50
  free ones.
- **Bot clients**, 10% of all clients. Each runs 10 accounts from one IP, and every account:
  - joins the moment the window opens, and retries a refused join after 200 ms
  - polls every 200 ms, whatever `Retry-After` says
  - orders up to the Seat Cap (2) the moment it is admitted, with Seats spread at random so its own
    accounts do not collide
- **Separate addresses:** every person and every bot client sends from its own address (k6 `--local-ips`
  on alias addresses), so the gateway's per-IP join limit (1 r/s, burst 5) sees them apart.

The share is read from PostgreSQL afterwards: the Seats of Paid Orders whose account is a bot account,
divided by all Seats sold. `sql/invariants-v2.sql` checks the Seat Cap and the other invariants.

## Results

CI, 2-CPU runner, scaled-down sale: 180 people, 20 bot clients × 10 accounts (10% of clients, 53% of
accounts), 200 Seats, a 40 s pre-sale window. Indicative only; the homelab run (#43) gives the number
for the report.

| Run | Sold | Bot Seats | Bot share | People who bought | Invariants |
| --- | --- | --- | --- | --- | --- |
| [45756799760](https://github.com/14m6d4/sa-phase-02/actions/runs/45756799760) | 200 / 200 (sold out) | 154 | **77%** | 36 of 180 | 0 violations |
| [45755169346](https://github.com/14m6d4/sa-phase-02/actions/runs/45755169346) | 182 / 200 | 48 | **26%** | 105 of 180 | (checked too early; see below) |

Homelab, full-size sale (#43, ADR 0005): 450 people, 50 bot clients × 10 accounts, 500 Seats.

| Run | Sold | Bot Seats | Bot share | People who bought | Invariants |
| --- | --- | --- | --- | --- | --- |
| `results/2026-12-06-phase2-bots-run2` (gateway ran out of files, fixed in `b8be15c`) | 500 / 500 (sold out) | 410 | **82%** | 65 of 450 | 0 violations |
| `results/2026-12-06-phase2-bots-run3` | 500 / 500 (sold out) | 406 | **81%** | 63 of 450 | 0 violations |
| `results/2026-12-11-phase2-bots-run1-per-address` (one place per client address, #104) | 500 / 500 (sold out) | 98 | **19.6%** | 285 of 450 | 0 violations |

`results/2026-12-06-phase2-bots-run1` is void: k6 stopped in setup on a 503 and nothing was sold. The run with
one place per client address (`6ddb34f`) refused 7,796 joins of the other 450 bot accounts with 409; 49 of the 50
bot accounts that got a place bought 2 Seats each, and one gave up.

- **The 77% run is the representative one.** The early line holds the 200 bot accounts and about 54 early
  people, in random order, so about 79% of the first places are bots. Seats run out after about 110
  Admissions, bots take 2 Seats and people 1.5, so bots get about 80% of the Seats.
- **The 26% run had the same harness, but never sold out.** It saturated the runner much harder (14,665 Orders
  refused with 503), so many bots and people gave up after failed pays. Its invariant check ran inside the
  payment voider's 2-minute lease; `invariants-v2.sql` now allows for the lease.
- **An earlier run was discarded.** It gave 5%, for two reasons, both fixed since:
  - Every bot ordered "the first free Seats", so all of them collided on two Seats. Bots now spread their picks.
  - The gateway reset connections, because `events {}` left nginx at 512 `worker_connections`. It now has 4096.
- **No Seat Cap overrun in any run.**

## Why bots get more than their share of clients

The Waiting Room makes the order of the line fair *per account*: those who join before the sale get a
random place, later arrivals line up by arrival, and each account has one place. It does not stop one
client from bringing many accounts.

- **Early joins.** All bot accounts are in line before the sale opens, against 30% of the people. So
  the random pre-sale order mostly shuffles bot accounts into the first places.
- **The join limit does not cap places per IP.** It slows one IP to about one join per second after a
  burst of 5, so ten accounts behind one IP are all in line within ~10 s, well inside any pre-sale
  window. It slows a bot IP down; it never stops it from queuing every account it has.
- **The Seat Cap is per account.** It bounds what each bot account buys (2 Seats), not what a bot client
  buys (20 Seats for 10 accounts).

Polling every 200 ms does not move a place in the line. It gives a small edge only: a bot learns of its
Admission up to `Retry-After` (at most 5 s) sooner than a person admitted at the same moment, and so
orders first among Customers admitted together.

## Decision on pre-registration

**Status: accepted, option A** (#18), one place per client address by default
(`WAITING_ROOM_PLACES_PER_ADDRESS`). The homelab runs (#43) give 82% and 81%, well above the 15% target, so the #18
trigger condition is met. The CI number is indicative: the sale overloads the 2-CPU runner, so sales and
payment-stub shed load with 503 for part of it.

**Expected with A: about 20% of the Seats, still above 15%. Measured: 19.6% (#104).**

1. Each bot client keeps one place, so the line holds 50 bot accounts and about 135 early people.
2. Every early place is served before the Seats run out: 50 × 2 + 135 × 1.5 ≈ 300 of 500 Seats.
3. So bots get about 100 of 500 Seats.

A removes multi-accounting behind one address. What remains is that every bot joins early and buys the full Seat
Cap. Only B, which picks who may join by lottery, brings bots near their 10% share of clients.

| Option | Stops | Costs |
| --- | --- | --- |
| A. At most N Waiting Room places per client IP per Gated Event (Redis counter in waiting-room, keyed by the gateway's `X-Forwarded-For`) | Many accounts behind one IP | Households and carrier NAT share an IP: N = 2-4 keeps them. A bot with many IPs (proxies) is not stopped |
| B. Pre-registration: Customers register interest before the sale, a lottery picks who may join, accounts verified (e.g. phone) | Multi-accounting at its source; a bot needs a verified identity per account | A new flow, a registration window, verification; the largest change and the largest delay for people |
| C. Stricter gateway join limit (e.g. 1 r/min per IP) | Slows bot IPs further | Hurts NATed people as much as bots; bots spread joins over the window anyway |

**Recommendation: A first, then B only if still above the target.**

- **A** is the cheapest way to remove the mechanism the measurement shows (many accounts behind one IP), and it
  stays inside the Waiting Room design of #18. Re-measure with `bots.sh` on the homelab.
- **B** follows, as #18 foresees, if bots still exceed 15%, for instance once bots spread accounts over many IPs.
- **C** is not recommended: it trades people's access for little bot resistance.

**Re-measured with A (#104):** bots got 19.6%, still above 15%, so the condition for B is met. B is out of phase
2's time (#18).
