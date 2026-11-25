package com.example.ticket.sales.adapter.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PendingOrderExistsException;

@Repository
class JdbcOrders implements Orders {

	private final JdbcClient jdbc;
	private final TransactionTemplate tx;
	private final Duration grace;

	/** A Pending Order whose Hold and grace have both passed: no payment can still complete it. */
	private static final String LAPSED = "status = 'PENDING' AND expires_at + make_interval(secs => :grace) <= now()";

	private static final int BATCH = 500;

	JdbcOrders(JdbcClient jdbc, PlatformTransactionManager transactions, @Value("${sales.grace}") Duration grace) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.grace = grace;
	}

	/**
	 * The Order creation of #23, retried once in a new transaction when a lock outlives lock_timeout. The lock
	 * is the Pending slot of an overlapping double click (or the sweeper on the lapsed Order): the uncommitted
	 * first click is invisible to a read, so only waiting on the slot again shows its outcome, its Order id
	 * (409) or a free slot if it rolled back. A second timeout answers 409 busy.
	 */
	@Override
	public Order place(long customerId, long eventId, List<Long> seatIds) {
		try {
			return tx.execute(s -> placeOnce(customerId, eventId, seatIds));
		}
		catch (DataAccessException e) {
			if (!lockTimeout(e)) {
				throw e;
			}
			return tx.execute(s -> placeOnce(customerId, eventId, seatIds));
		}
	}

	private static boolean lockTimeout(DataAccessException e) {
		return NestedExceptionUtils.getMostSpecificCause(e) instanceof java.sql.SQLException sql
				&& "55P03".equals(sql.getSQLState());
	}

	/** Statement for statement the Order creation of #23, in READ COMMITTED; any rejection rolls all of it back. */
	private Order placeOnce(long customerId, long eventId, List<Long> seatIds) {
		jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();

		end(OrderStatus.EXPIRED, "customer_id = :customer AND event_id = :event AND " + LAPSED,
				Map.of("customer", customerId, "event", eventId));

		var created = jdbc.sql("""
				INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
				SELECT :customer, id, 'PENDING', :count, now() + make_interval(mins => hold_minutes)
				FROM events WHERE id = :event AND status = 'ON_SALE' AND now() < starts_at
				ON CONFLICT (customer_id, event_id) WHERE status = 'PENDING' DO NOTHING
				RETURNING id, expires_at, created_at""")
			.param("customer", customerId)
			.param("count", seatIds.size())
			.param("event", eventId)
			.query((rs, n) -> new Created(rs.getLong("id"), instant(rs, "expires_at"), instant(rs, "created_at")))
			.optional()
			.orElseThrow(() -> rejectSlot(customerId, eventId));

		// Serialised per Customer and Event by the Pending slot above, so no lock is needed.
		var event = jdbc.sql("""
				SELECT name, seat_cap >= :count + (SELECT coalesce(sum(seat_count), 0) FROM orders
				                                   WHERE customer_id = :customer AND event_id = :event AND status = 'PAID') AS within_cap
				FROM events WHERE id = :event""")
			.param("count", seatIds.size())
			.param("customer", customerId)
			.param("event", eventId)
			.query((rs, n) -> new EventRow(rs.getString("name"), rs.getBoolean("within_cap")))
			.single();
		if (!event.withinCap()) {
			throw new OrderRejectedException("seat cap exceeded");
		}

		// Seat locks last, held shortest; never wait on a Seat another Order is claiming.
		List<Long> locked = jdbc.sql("""
				SELECT id FROM seats
				WHERE event_id = :event AND id = ANY(:ids) AND (order_id IS NULL OR claimed_until < now())
				ORDER BY id FOR UPDATE SKIP LOCKED""")
			.param("event", eventId)
			.param("ids", seatIds.toArray(Long[]::new))
			.query(Long.class)
			.list();
		if (locked.size() < seatIds.size()) {
			throw rejectClaim(eventId, seatIds);
		}
		Instant claimedUntil = created.expiresAt().plus(grace);
		jdbc.sql("UPDATE seats SET order_id = :order, claimed_until = :until WHERE id = ANY(:ids)")
			.param("order", created.id())
			.param("until", claimedUntil.atOffset(ZoneOffset.UTC))
			.param("ids", locked.toArray(Long[]::new))
			.update();
		publish(change(eventId, created.id(), customerId, OrderStateChanged.Status.PENDING, locked,
				created.createdAt(), claimedUntil));
		return new Order(created.id(), customerId, eventId, event.name(), OrderStatus.PENDING, seatIds, created.expiresAt(),
				created.createdAt());
	}

	/**
	 * The sweeper of #23, one pass: Pending Orders of a Cancelled Event become Cancelled, then those past grace
	 * become Expired; either frees its Seats and writes one outbox row per Order. Batches of {@value #BATCH}, each its
	 * own transaction, skipping Orders another instance or a pay is holding.
	 */
	@Override
	public int sweep() {
		return drain(OrderStatus.CANCELLED, """
				id IN (SELECT o.id FROM orders o JOIN events e ON e.id = o.event_id
				       WHERE o.status = 'PENDING' AND e.status = 'CANCELLED'
				       LIMIT %d FOR UPDATE OF o SKIP LOCKED)""".formatted(BATCH))
				+ drain(OrderStatus.EXPIRED, "id IN (SELECT id FROM orders WHERE " + LAPSED
						+ " ORDER BY expires_at LIMIT " + BATCH + " FOR UPDATE SKIP LOCKED)");
	}

	/** Ends batches of the Orders {@code where} selects until a batch comes back short. */
	private int drain(OrderStatus status, String where) {
		int drained = 0;
		int batch;
		do {
			try {
				batch = tx.execute(s -> {
					jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
					return end(status, where, Map.of());
				});
			}
			catch (DataAccessException e) {
				if (!lockTimeout(e)) {
					throw e;
				}
				return drained; // a Seat held past lock_timeout: the next second retries this batch
			}
			drained += batch;
		}
		while (batch == BATCH);
		return drained;
	}

	@Override
	public Optional<Order> find(long customerId, long orderId) {
		return jdbc.sql("""
				SELECT o.id, o.event_id, e.name, o.expires_at, o.created_at,
				       CASE WHEN o.status = 'PENDING' AND o.expires_at <= now() THEN 'EXPIRED' ELSE o.status END AS status,
				       ARRAY(SELECT s.id FROM seats s WHERE s.order_id = o.id ORDER BY s.id) AS seat_ids
				FROM orders o JOIN events e ON e.id = o.event_id
				WHERE o.id = :order AND o.customer_id = :customer""")
			.param("order", orderId)
			.param("customer", customerId)
			.query((rs, n) -> new Order(rs.getLong("id"), customerId, rs.getLong("event_id"), rs.getString("name"),
					OrderStatus.valueOf(rs.getString("status")), List.of((Long[]) rs.getArray("seat_ids").getArray()),
					instant(rs, "expires_at"), instant(rs, "created_at")))
			.optional();
	}

	/**
	 * Ends the Pending Orders matching {@code where} with {@code status}, frees their Seats and writes their
	 * outbox rows, in the caller's transaction. Returns how many it ended.
	 */
	private int end(OrderStatus status, String where, Map<String, Object> params) {
		List<OrderStateChanged> changes = jdbc.sql("""
				WITH ended AS (
				    UPDATE orders SET status = :status
				    WHERE status = 'PENDING' AND %s
				    RETURNING id, event_id, customer_id),
				freed AS (
				    UPDATE seats SET order_id = NULL, claimed_until = NULL
				    WHERE order_id IN (SELECT id FROM ended)
				    RETURNING id, old.order_id AS order_id)
				SELECT e.id, e.event_id, e.customer_id, now() AS at,
				       coalesce(array_agg(f.id ORDER BY f.id) FILTER (WHERE f.id IS NOT NULL), '{}') AS seat_ids
				FROM ended e LEFT JOIN freed f ON f.order_id = e.id GROUP BY e.id, e.event_id, e.customer_id""".formatted(where))
			.params(params)
			.param("status", status.name())
			.param("grace", grace.toSeconds())
			.query((rs, n) -> change(rs.getLong("event_id"), rs.getLong("id"), rs.getLong("customer_id"),
					OrderStateChanged.Status.valueOf(status.name()), List.of((Long[]) rs.getArray("seat_ids").getArray()),
					instant(rs, "at"), null))
			.list();
		changes.forEach(this::publish);
		return changes.size();
	}

	/**
	 * No row inserted: the Customer already has a Pending Order here, the Event does not exist (404), or it is
	 * not On Sale. Asked only after the insert failed, so the placed Order pays for no extra query.
	 */
	private RuntimeException rejectSlot(long customerId, long eventId) {
		return jdbc.sql("SELECT id FROM orders WHERE customer_id = :customer AND event_id = :event AND status = 'PENDING'")
			.param("customer", customerId)
			.param("event", eventId)
			.query(Long.class)
			.optional()
			.<RuntimeException>map(PendingOrderExistsException::new)
			.orElseGet(() -> jdbc.sql("SELECT 1 FROM events WHERE id = :event").param("event", eventId).query().optionalValue()
				.<RuntimeException>map(found -> new OrderRejectedException("event is not on sale"))
				.orElseGet(() -> new NotFoundException("no such event")));
	}

	/** Fewer Seats locked than asked: one is claimed (409), or not a Seat of this Event (404). Failure path only. */
	private RuntimeException rejectClaim(long eventId, List<Long> seatIds) {
		int existing = jdbc.sql("SELECT count(*) FROM seats WHERE event_id = :event AND id = ANY(:ids)")
			.param("event", eventId)
			.param("ids", seatIds.toArray(Long[]::new))
			.query(Integer.class)
			.single();
		return existing < seatIds.size() ? new NotFoundException("no such seat in this event")
				: new OrderRejectedException("a seat is already claimed");
	}

	/** Writes the change to the outbox; its row id becomes the eventVersion. */
	private void publish(OrderStateChanged change) {
		jdbc.sql("INSERT INTO outbox (id, event_id, payload) VALUES (:id, :event, :payload)")
			.param("id", change.eventVersion())
			.param("event", change.eventId())
			.param("payload", OrderStateChanged.toJson(change))
			.update();
	}

	private OrderStateChanged change(long eventId, long orderId, long customerId, OrderStateChanged.Status status,
			List<Long> seatIds, Instant at, Instant claimedUntil) {
		long version = jdbc.sql("SELECT nextval(pg_get_serial_sequence('outbox', 'id'))").query(Long.class).single();
		return new OrderStateChanged(eventId, version, orderId, customerId, status, seatIds, at, claimedUntil);
	}

	private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
		return rs.getObject(column, OffsetDateTime.class).toInstant();
	}

	private record EventRow(String name, boolean withinCap) {
	}

	private record Created(long id, Instant expiresAt, Instant createdAt) {
	}
}
