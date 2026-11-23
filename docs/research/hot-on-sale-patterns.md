# Hot on-sale patterns: waiting rooms, load leveling, reservations, idempotency, anti-bot

Research ticket: [#6](https://github.com/14m6d4/sa-phase-02/issues/6) (map: [#1](https://github.com/14m6d4/sa-phase-02/issues/1)).
Vietnamese: [hot-on-sale-patterns.vi.md](hot-on-sale-patterns.vi.md). Sources were read on 2026-11-23. Claims marked **[uncertain]** are inferences or could not be confirmed from a primary source.

## Answer in brief

A hot on-sale is three problems that need different tools:

1. **Fast** - keep the origin below its knee: admit users at a fixed rate in front of the app (virtual waiting room), serve the read-heavy seat map from cache or a precomputed view, and push or poll cheap deltas instead of re-reading the whole map.
2. **Correct** - one seat, one buyer: the database is the arbiter (unique constraint or row lock), holds expire on a clock, and every state-changing call (hold, order, pay) is idempotent so retries under load do not double-book or double-charge.
3. **Fair** - the order users get in is set before the app sees them (randomised pre-queue, then FIFO), per-user caps are enforced atomically, and bots are filtered at the edge (challenge tokens, pre-registration such as Ticketmaster Verified Fan).

Phase 1 already gets the core of (2) right for single seats (a partial unique index on active holds). The cheapest, most measurable phase 2 wins are: idempotency keys on order and pay, atomic per-user caps, a seat-map cache, and an admission gate (rate limiting / token bucket) in front of hold and order. A real third-party waiting room is out of scope for an on-premise benchmark; an in-app admission gate is the same pattern and can be measured.

## Evidence from the real world

- **Ticketmaster, Taylor Swift Eras Tour (Nov 2022).** Ticketmaster says "over 3.5 million people pre-registered" for Verified Fan, about 1.5 million got codes and 2 million were waitlisted; the on-sale saw "3.5 billion total system requests", 4x its previous peak, driven partly by "the staggering number of bot attacks", and about 15% of interactions had problems. Source: <https://business.ticketmaster.com/press-release/taylor-swift-the-eras-tour-onsale-explained/>. Takeaway: pre-registration caps demand *before* the sale, yet the request volume still exceeded capacity - admission control in front of the app is necessary, not optional.
- **Cloudflare Waiting Room.** Two knobs: "total active users" (concurrent users allowed) and "new users per minute" (influx rate); a user stays active for "session duration" minutes; state is a cookie; waiting browsers refresh every 20 s; queueing methods are FIFO, Random, Passthrough and Reject, and during pre-queueing no one is admitted. Sources: <https://developers.cloudflare.com/waiting-room/about/>, <https://developers.cloudflare.com/waiting-room/reference/queueing-methods/>.
- **Queue-it.** Early arrivals wait on a countdown; at sale start "all visitors in the pre-queue are randomized, just like a raffle", later arrivals are FIFO; the operator sets the outflow rate and admitted users get "a unique Queue token". Source (vendor blog, so lower trust): <https://queue-it.com/blog/virtual-waiting-room/>.
- **AWS Virtual Waiting Room on AWS** is discontinued; AWS now points to Marketplace or a CloudFront Functions DIY approach. Source: <https://aws.amazon.com/solutions/implementations/virtual-waiting-room-on-aws/>.
- **Threat model.** OWASP lists *OAT-005 Scalping* ("Obtain limited-availability and/or preferred goods/services by unfair methods") and *OAT-021 Denial of Inventory* ("Deplete goods or services stock without completing the purchase", a.k.a. seat spinning). Sources: <https://owasp.github.io/www-project-automated-threats-to-web-applications/assets/oats/EN/OAT-005_Scalping>, <https://owasp.github.io/www-project-automated-threats-to-web-applications/assets/oats/EN/OAT-021_Denial_of_Inventory>. In the US, the BOTS Act makes bypassing a ticket issuer's access controls unlawful for venues over 200 seats: <https://www.ftc.gov/legal-library/browse/statutes/better-online-ticket-sales-act>.

## Technique to pattern map

Pattern names and links are from the Azure Architecture Center catalog, <https://learn.microsoft.com/en-us/azure/architecture/patterns/> (page dated 2026-05-03).

| Technique | Goal | Azure pattern(s) | What it costs to evaluate (this project) |
|---|---|---|---|
| Virtual waiting room / admission gate | Fast, fair | [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling), [Queue-Based Load Leveling](https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling), [Gatekeeper](https://learn.microsoft.com/en-us/azure/architecture/patterns/gatekeeper), [Static Content Hosting](https://learn.microsoft.com/en-us/azure/architecture/patterns/static-content-hosting) (the waiting page) | Low to medium. An in-app token bucket or admitted-session table on hold/order endpoints; measure p95/p99 and error rate of admitted users vs. no gate under the same k6/JMeter spike. A hosted waiting room (Cloudflare, Queue-it) cannot run on Kaggle and needs a public domain - **skip**. |
| Randomised pre-queue then FIFO | Fair | No direct catalog entry **[uncertain: closest is Priority Queue / Throttling]** | Low. Fairness metric: correlation between arrival time and admission order, or share of purchases by the top N fastest clients. |
| Async order/hold pipeline | Fast (smooths DB load) | [Queue-Based Load Leveling](https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling), [Competing Consumers](https://learn.microsoft.com/en-us/azure/architecture/patterns/competing-consumers), [Asynchronous Request-Reply](https://learn.microsoft.com/en-us/azure/architecture/patterns/asynchronous-request-reply) | Medium to high. Changes the API (202 + status endpoint) and the client. Can use a Postgres table with `FOR UPDATE SKIP LOCKED` as the queue instead of a broker. Measure DB CPU/connections flatness and end-to-end time-to-confirmation, not just HTTP latency. |
| Seat-map caching | Fast | [Cache-Aside](https://learn.microsoft.com/en-us/azure/architecture/patterns/cache-aside), [Materialized View](https://learn.microsoft.com/en-us/azure/architecture/patterns/materialized-view), [CQRS](https://learn.microsoft.com/en-us/azure/architecture/patterns/cqrs) (read side) | Low. Spring Cache (Caffeine, in-process) with a short TTL or evict-on-hold. Measure seat-map p95 and DB queries/s. Must also measure staleness: holds that fail because the map showed a seat free. |
| Push seat updates | Fast (fewer polls), UX | [Publisher-Subscriber](https://learn.microsoft.com/en-us/azure/architecture/patterns/publisher-subscriber) | Medium. Spring MVC `SseEmitter`; needs a custom async executor and heartbeats. Load-testing thousands of open SSE connections needs a tool that holds streams (k6 has no native SSE **[uncertain, check xk6 extensions]**). Probably not worth it in 3 weeks. |
| Inventory reservation with expiry (hold) | Correct, fair (anti seat-spinning) | No single entry; relates to [Compensating Transaction](https://learn.microsoft.com/en-us/azure/architecture/patterns/compensating-transaction) (release on expiry/failure) and [Scheduler Agent Supervisor](https://learn.microsoft.com/en-us/azure/architecture/patterns/scheduler-agent-supervisor) (sweeper) **[uncertain mapping]** | Low. Concurrency test: N clients hold the same seat, assert exactly 1 success; hold then wait past expiry, assert seat free. Correctness tests, not perf. |
| Idempotent hold / order / payment | Correct | [Idempotent Consumer](https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer), [Retry](https://learn.microsoft.com/en-us/azure/architecture/patterns/retry) | Low. `Idempotency-Key` header + unique constraint; test by replaying the same request concurrently and asserting one order / one payment. |
| Per-user caps, rate limits | Fair | [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling) (per-principal limits), [Rate Limiting](https://learn.microsoft.com/en-us/azure/architecture/patterns/rate-limiting-pattern) (client side) | Low. Concurrent holds by one user, assert count <= max. |
| Anti-bot (challenge, pre-registration) | Fair | [Gatekeeper](https://learn.microsoft.com/en-us/azure/architecture/patterns/gatekeeper), [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling) | High to evaluate meaningfully: needs a bot model. Turnstile needs a real browser and Cloudflare keys. Document only, or stub as a "presale code" check. |
| Isolate the on-sale path | Fast (protects rest of app) | [Bulkhead](https://learn.microsoft.com/en-us/azure/architecture/patterns/bulkhead), [Circuit Breaker](https://learn.microsoft.com/en-us/azure/architecture/patterns/circuit-breaker) | Low to medium. Separate connection pool / executor for hold+order; measure that browse latency stays flat during a hold spike. |

Note: Rate Limiting in the Azure catalog is about a *client* pacing its calls to a throttled service; the server-side "reject over quota" behaviour is the *Throttling* pattern ("Per-principal rate limits: Reject requests from a user who already exceeded the configured rate").

## Technique notes with sources

### Admission control (waiting room)

- Azure Throttling lists strategies: per-principal rate limits, graceful feature degradation, load leveling via a queue, priority-based deferral; and says throttling "maintains stability while the system scales out". <https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling>
- Queue-Based Load Leveling warns: "If your average producer rate exceeds the consumer rate, the queue continues to grow and latency increases", and it "might not be suitable when the caller requires a low-latency, synchronous response". Autoscaling consumers without bounding their downstream rate "only moves the overload to downstream dependencies". <https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling>
- A waiting room is load leveling applied to *users* rather than messages: the outflow rate (Cloudflare's "new users per minute") is the consumer rate, sized below the backend's measured capacity. **[inference]**

### Load leveling inside the app

- Postgres can be the queue: `SELECT ... FOR UPDATE SKIP LOCKED`; the docs warn that skipping locked rows "provides an inconsistent view of the data, so this is not suitable for general purpose work, but can be used to avoid lock contention with multiple consumers accessing a queue-like table". <https://www.postgresql.org/docs/current/sql-select.html>
- Competing consumers do not guarantee order; "Design the system so that it processes messages idempotently". <https://learn.microsoft.com/en-us/azure/architecture/patterns/competing-consumers>
- Asynchronous Request-Reply: return HTTP 202 with a status location, client polls. <https://learn.microsoft.com/en-us/azure/architecture/patterns/asynchronous-request-reply>

### Seat map reads

- Cache-Aside "doesn't guarantee consistency between the data store and the cache"; between a write and the next read "a reader can experience a cache miss or briefly see stale data"; a local in-memory cache per instance can diverge between instances. <https://learn.microsoft.com/en-us/azure/architecture/patterns/cache-aside>
- Materialized View: "the maximum staleness window is a direct consequence of the refresh interval". <https://learn.microsoft.com/en-us/azure/architecture/patterns/materialized-view>
- For seats, staleness is acceptable on the *read* path only because the *write* path (hold) is still checked by the database. The cache must never be the source of truth for availability. **[design inference]**
- Push: Spring MVC `SseEmitter`; caveats: no disconnect notification (send heartbeats), writes block an `AsyncTaskExecutor` thread and "the default executor is not suitable for production under load". <https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html>

### Reservation and expiry

- Postgres row locks: `FOR UPDATE` blocks other writers/lockers of the row, not plain reads; `NOWAIT` errors instead of waiting. Advisory locks are application-enforced and capped by `max_locks_per_transaction`. <https://www.postgresql.org/docs/current/explicit-locking.html>, <https://www.postgresql.org/docs/current/sql-select.html>
- Expiry is the defence against OAT-021 denial of inventory: a held seat with no payment returns to stock after a bounded time.

### Idempotent payment

- Stripe: client-generated key (V4 UUID suggested, up to 255 chars); for API v1 Stripe "saves the status code and body of the first request ... Retries with the same key return the saved response, including `500` errors"; keys can be pruned after 24 h; parameters are compared to the original and mismatches error; a request that "conflicts with another request that's executing concurrently" is not saved and can be retried. <https://docs.stripe.com/api/idempotent_requests>
- IETF draft `draft-ietf-httpapi-idempotency-key-header-09` (Internet-Draft, not an RFC): retry during processing -> **409 Conflict**; same key with a different payload -> **422**; missing required key -> **400**; optional payload fingerprint. <https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/>
- Azure Idempotent Consumer: check the dedup store, and "process the message and record the key in a single atomic operation". In a Postgres-only app this is one transaction with a unique constraint on the key. <https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer>

### Anti-bot

- Cloudflare Turnstile: tokens are valid 300 s and "intended for single use"; "You must call the Siteverify API to complete your Turnstile implementation" - the widget alone protects nothing. <https://developers.cloudflare.com/turnstile/get-started/server-side-validation/>
- Pre-registration (Verified Fan) moves bot filtering before the sale and caps demand; Ticketmaster's own Eras Tour numbers above. The Verified Fan help page could not be fetched (404), so its mechanics beyond the press release are **[uncertain]**.

## What this means for the phase 1 baseline

Read from `phase-01-baseline`-era code in this worktree (`src/main/java/com/example/ticket/service/EventService.java`, `OrderService.java`, `src/main/resources/db/migration/V1__create_schema.sql`, `V5__create_orders_and_order_items.sql`). These are code-reading findings, not yet reproduced by a test.

| Area | Phase 1 state | Gap vs. patterns above |
|---|---|---|
| Seat double-hold | `CREATE UNIQUE INDEX ux_seat_holds_taken_seat ON seat_holds (seat_id) WHERE status IN ('ACTIVE','CONVERTED')`; insert caught as `DataIntegrityViolationException` | Good: the DB is the arbiter. Keep it. |
| Hold expiry | Lazy: `expireStaleHolds(seatId, now)` runs only when someone tries to hold that seat; reads filter `expires_at > now()` | Correct for writes; expired rows stay `ACTIVE` until touched, so `status` alone is misleading for reports. No sweeper. |
| Per-user seat cap | `countHeldOrPurchasedSeatsByUser` then insert, in a default (READ COMMITTED) transaction | Check-then-act race: concurrent holds by one user can each pass the count and exceed `maxSeatsPerUser` **[likely, needs a concurrency test]**. |
| Order creation | `existsByHoldIdAndStatus(holdId, PENDING)` then insert; `orders.hold_id` has only a non-unique index | Check-then-act race: two concurrent `POST /orders` for one hold can both create a PENDING order **[likely, needs a concurrency test]**. No idempotency key. |
| Payment | `payOrder` reads status, sets `PAID`; no row lock, no `@Version`, no idempotency key | Concurrent or retried pay calls are not deduplicated; outcome under concurrency depends on ticket insertion constraints **[uncertain]**. |
| Admission / rate limiting | None found | Every user hits Postgres directly during a spike. |
| Seat map | Read straight from Postgres per request | No cache or precomputed view. |
| Anti-bot | None (JWT auth only) | Out of scope to evaluate meaningfully; document. |

## Recommended evaluation shortlist (3 weeks, 4 people)

Ordered by impact per effort; each has a measurable before/after on the same infrastructure.

1. **Correctness under concurrency** (hold, cap, order, pay): idempotency key + unique constraints / `SELECT ... FOR UPDATE`. Metric: oversell/duplicate count under N concurrent identical requests (baseline expected > 0 for cap and order **[to verify]**, target 0).
2. **Seat-map cache-aside** (Caffeine, short TTL, evict on hold/release). Metric: seat-map p95 and DB queries/s at fixed RPS; plus failed-hold rate caused by stale reads.
3. **Admission gate** (token bucket or bounded active-session count on hold/order; reject with 429 + `Retry-After` or a "waiting" response). Metric: p99 and error rate of admitted requests during a spike above capacity; throughput of successful purchases.
4. **Bulkhead** for the on-sale path (separate Hikari pool or executor). Metric: browse-endpoint latency during a hold spike.

Skip for this phase: hosted waiting rooms, Turnstile/CAPTCHA, SSE push, broker-based async pipeline - each needs infrastructure or client changes that the Kaggle CPU run cannot exercise fairly **[judgement]**.

## Sources

- Azure Architecture Center, Cloud Design Patterns: <https://learn.microsoft.com/en-us/azure/architecture/patterns/> and the pattern pages linked in the table above.
- Cloudflare Waiting Room: <https://developers.cloudflare.com/waiting-room/about/>, <https://developers.cloudflare.com/waiting-room/reference/queueing-methods/>
- Cloudflare Turnstile server-side validation: <https://developers.cloudflare.com/turnstile/get-started/server-side-validation/>
- Queue-it (vendor blog): <https://queue-it.com/blog/virtual-waiting-room/>
- AWS Virtual Waiting Room (discontinued notice): <https://aws.amazon.com/solutions/implementations/virtual-waiting-room-on-aws/>
- Ticketmaster Eras Tour statement: <https://business.ticketmaster.com/press-release/taylor-swift-the-eras-tour-onsale-explained/>
- Stripe idempotent requests: <https://docs.stripe.com/api/idempotent_requests>
- IETF Idempotency-Key draft: <https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/>
- PostgreSQL SELECT locking clause: <https://www.postgresql.org/docs/current/sql-select.html>; explicit locking: <https://www.postgresql.org/docs/current/explicit-locking.html>
- Spring MVC async / SSE: <https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html>
- OWASP OAT-005, OAT-021: links above. FTC BOTS Act: <https://www.ftc.gov/legal-library/browse/statutes/better-online-ticket-sales-act>
