# Opt-in high-availability overlay for PostgreSQL, Redis and Kafka

English | [Tiếng Việt](0007-infrastructure-high-availability.vi.md)

We add an opt-in overlay, `docker-compose.ha.yml`, that replicates PostgreSQL, Redis and Kafka. The default topology
and its numbers stay unchanged: every measured number in the improvement report comes from the default topology.

**The problem.** The default topology (`docker-compose.yml`, ADR 0002) runs one PostgreSQL, one Redis, one Kafka
broker (KRaft, replication factor 1) and one Nginx gateway. Each is a single point of failure. The services degrade
in a controlled way when one goes, but nothing takes over (ADR 0004, ADR 0006):

- Without PostgreSQL, sales fails fast with 503.
- Without Redis, login and Gated Events fail closed.
- Without Kafka, catalogue serves its last views.

**Not a target.** Infrastructure high availability was never a target. The availability targets of #10 cover killing
one app instance and a database unreachable for about 20 s, both measured on the default topology (ADR 0005).

The overlay consists of:

- **PostgreSQL under Patroni 4.1.5, with 3 etcd nodes.** One primary and two replicas: `postgres` is node `pg1`, plus
  `pg2` and `pg3`.
  - `synchronous_mode` with `synchronous_node_count: 1`, not strict: a commit waits for one synchronous standby, and
    only that standby may be promoted, so no acknowledged commit is lost. With no standby left, the primary keeps
    taking writes alone.
  - `ttl` is 20 s (Patroni's minimum: it raises anything lower), `loop_wait` 2 s, `retry_timeout` 4 s.
  - `primary_start_timeout` is 0, so a dead primary is not given time to restart in place.
- **No proxy in front of PostgreSQL.** sales, identity and catalogue connect with a pgjdbc multi-host URL
  (`pg1,pg2,pg3`, `targetServerType=primary`, `hostRecheckSeconds=2`): the driver finds the node that is primary
  now. No HAProxy, so no extra hop and no extra single point of failure.
- **Redis under Sentinel.** One primary and one replica, watched by 3 Sentinels (quorum 2,
  `down-after-milliseconds` 3000). identity and waiting-room reach Redis through the Sentinels; Lettuce follows a
  failover without a code change.
  - Redis runs on fixed IP addresses in the overlay, because Sentinel resolves a hostname in its event loop.
  - The name of a dead container is gone from Docker's DNS, so each failed lookup stalled the loop and sent every
    Sentinel into TILT mode (first run below).
- **Kafka on 3 KRaft nodes**, each a broker and a controller: replication factor 3 and `min.insync.replicas` 2 for
  the sales topic, the offsets and the transaction log.
  - The relay produces with `acks=all`, so a write survives the loss of one node.
  - catalogue and waiting-room create the topic with the replication they are given
    (`<service>.kafka.replication-factor`, `<service>.kafka.min-insync-replicas`). The defaults keep the default
    topology as it was.
- **Fast DNS failures.** Every container that looks up a peer during a failover (Patroni, the Sentinels and the
  services) gives up a lookup after one 1 s try: on Docker Desktop a lookup of a stopped container's name otherwise
  fails only after 8 s.
- **The gateway is documented only.** Nginx keeps only its 1 s micro-cache and the per-IP rate-limit counters, and
  can lose both. Two instances behind a virtual IP (keepalived/VRRP or a cloud load balancer) would therefore remove it
  as a single point of failure, but each would count the rate limits on its own. That VIP lives outside a Compose stack
  on one host; the overlay keeps one gateway.

Run it with `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:` (the header of
[`docker-compose.ha.yml`](../../docker-compose.ha.yml)). `deploy/pg-primary.sh` finds the current PostgreSQL
primary for the scripts that run `psql`; `deploy/smoke.sh` and `loadtest/faults.sh` work under either topology.

## Considered Options

- **Make the overlay the default**: rejected. The measured runs, their CPU split and CI use the default topology;
  replicas on the same `sut` CPUs would change every number, and on one host they add no physical redundancy.
- **HAProxy (or PgBouncer) in front of Patroni**, routing by Patroni's REST health check: rejected. One more hop on
  every query and one more component that needs its own redundancy (two instances and a VIP); pgjdbc's multi-host
  URL already finds the primary.
- **Strict synchronous mode**: rejected. With both standbys down, the primary would refuse writes. Non-strict
  keeps sales selling on one node, at the cost of writes that only one node holds until a standby returns.
- **Asynchronous replication**: rejected. A failover could lose acknowledged commits, among them Paid Orders,
  and data integrity comes first (#10).
- **Kubernetes operators (CloudNativePG, Strimzi, Redis operators)**: rejected for the reason of ADR 0002: no
  Kubernetes on one VM, and deployability has no target.
- **Redis Cluster**: rejected. Redis holds small ephemeral state (ADR 0002); sharding adds nothing, and the
  Waiting Room's Lua scripts would need every key of a call in one hash slot. Sentinel keeps one keyspace.
- **Kafka with `min.insync.replicas` 1**: rejected. An acknowledged outbox event could live on one node only;
  with 2 of 3 the loss of any one node loses no acknowledged event and still accepts writes.

## Consequences

- **The overlay protects against the loss of a process or a container, not of the host.** Every replica runs on
  the same Docker host, and on the same disk; a real deployment puts the nodes on separate machines.
- **The gateway stays a single point of failure** in both topologies until a VIP outside the stack is added.
- **A PostgreSQL failover takes at least Patroni's `ttl`** (20 s): the dead primary's leader key must expire before
  a standby takes over. Writes fail fast with 503 meanwhile, as in a database outage (ADR 0005).
- **Redis replication is asynchronous.** A promoted replica can miss the last writes before the kill: a few login
  failure counts or Waiting Room places. This is accepted because Redis holds no business data and no Seat
  ownership (ADR 0002, ADR 0003).
- **More containers**: 3 etcd, 2 more PostgreSQL nodes, a Redis replica, 3 Sentinels and 2 more Kafka nodes. Each
  has its own `cpuset` variable (`PG2_CPUS`, `ETCD1_CPUS`, `SENTINEL1_CPUS`, `KAFKA2_CPUS` and the rest).

## Results

Two of the three goals set with the overlay were met. After a PostgreSQL primary kill, writes came back in 38 s
against the 30 s goal, with no Paid Order lost.

**Setup.** Measured with `loadtest/faults.sh` on Docker Compose with the overlay, on a developer machine (Docker
Desktop), not on the homelab. A steady `book` load at 20 it/s runs against two sales instances: 20 s warm-up, the
kill, 20 s of fault, 40 s of cool-down. Data: `results/2026-12-15-ha-compose-*`.

**Recovery** counts from the kill to the first of 3 consecutive seconds with no failed request and p95 under 200 ms.

| Fault | Goal | Measured |
| --- | --- | --- |
| Kill the PostgreSQL primary | writes back within 30 s; invariants hold; no Paid Order lost | writes back after 38 s; 11 of 11 invariants with 0 violations; 0 Paid Orders lost |
| Kill a Kafka node (the active KRaft controller) | <= 1% failed | 0 of 1,121 requests failed; recovered 1 s after the kill |
| Kill the Redis primary | login back within 15 s | replica promoted after 8.9 s; login back after 9 s |

**PostgreSQL primary killed** (`kill-pg-primary-run2`). No acknowledged write was lost, because the synchronous
standby was promoted. The invariants after the settle show 0 violations in all 11 checks. Every Order whose payment k6
saw succeed is Paid in the database (0 lost; 912 Paid Orders in the Event).

The 38 s until writes came back split into:

- About 21 s for Patroni to promote the synchronous standby: the leader key's 20 s `ttl`, a floor of the leader-lease
  design.
- About 13 s more before sales wrote again, although the new primary took writes at once (explained below).
- A few seconds more until 3 consecutive seconds were clean.

The cause of the 13 s is inferred from the sales logs. Until 32 s after the kill pgjdbc found no primary
(`Could not find a server with specified targetServerType: primary`), and the database breaker stayed open until 34 s.
Hikari backs off between failed connection attempts (up to 5 s) and the breaker waits 2 s before it tries again.

During the fault, 548 of 661 requests failed (547 of them 503), each within 0.65 s (failure p95 508 ms): sales failed
fast and nothing piled up.

The first run (`kill-pg-primary-run1`, before the fast DNS failures) took 41 s. Patroni promoted after 22.6 s (the
`ttl` plus an 8 s lookup of the dead peer), and pgjdbc kept retrying the dead host until 12.5 s after the promotion.

**A Kafka node killed** (`kill-kafka-broker`). The killed node was `kafka2`, also the active KRaft controller,
started again 20 s later. Of 1,121 requests in the fault window none failed; the quorum elected a new controller and
the partitions moved to the in-sync replicas. Invariants: 0 violations.

**Redis primary killed** (`kill-redis-primary-run2`). Sentinel promoted the replica 8.9 s after the kill, and login
answered 200 again after 9 s, against the 15 s goal. identity's Lettuce client followed the Sentinels to the new
primary with no code change. The `book` load does not touch Redis (0 of 862 requests failed), so a probe that logged in
twice a second measured the login.

The first run (`kill-redis-primary-run1`, Redis named by hostname) is the TILT case above: no Sentinel promoted within
60 s and login answered 503 for the whole fault window. The fixed addresses come from it.

The run directories record the commits they ran at before the branch was rebased onto the docs changes; the code is
the same (`results/README.md` maps them).
