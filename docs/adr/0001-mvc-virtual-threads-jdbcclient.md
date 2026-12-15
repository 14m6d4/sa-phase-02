# Spring MVC on virtual threads with JdbcClient, no JPA

English | [Tiếng Việt](0001-mvc-virtual-threads-jdbcclient.vi.md)

Every service is Spring Boot 4.1 on Java 25: blocking Spring MVC with virtual threads enabled
(`spring.threads.virtual.enabled=true`). Data access uses Spring's `JdbcClient` with Flyway.
We do not use JPA/Hibernate, WebFlux or R2DBC.

**Why no ORM.** Our integrity rules are plain SQL, and an ORM's dirty checking and flush order hide these
statements instead of making them easier to write:

- conditional updates such as `UPDATE ... WHERE status = 'PENDING' AND expires_at > now()`
- partial unique indexes
- `FOR UPDATE SKIP LOCKED` sweepers
- an outbox row written in the same transaction

**Why no reactive I/O.** It gives nothing extra when the real limit is the PostgreSQL connection pool. It
would also force a rewrite onto R2DBC and drop JDBC Flyway.

## Considered Options

- **JPA/Hibernate, as in phase 1**: rejected for the reasons above. Phase 1's JPA services read
  an entity, check its state in Java and save it back, with no lock or version. That pattern is
  behind the races I1, I2, I3 and I5 that this phase fixes.
- **WebFlux + R2DBC**: rejected. More complexity with no throughput gain against a fixed pool.
- **Quarkus / Micronaut / Helidon**: rejected. Deployability has no target, and every library in
  the stack integrates with Spring.

## Consequences

- With virtual threads there is no request thread pool to cap concurrency. The Hikari pool
  (`maximumPoolSize`, `connectionTimeout` ~500 ms) is the real bulkhead and must be sized
  per service.
- HikariCP is pinned to 7.1.0 or later. 7.0.2, the version Boot 4.1.3 manages, has a
  virtual-thread yield spin in `ConcurrentBag` under the pool contention a hot sale causes.
- Each persistence adapter maps rows by hand. That is the price of keeping every
  integrity-relevant statement visible in the code.
