package com.example.ticket.sales.adapter.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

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
	private final Duration hold;
	private final Duration grace;

	JdbcOrders(JdbcClient jdbc, PlatformTransactionManager transactions, @Value("${sales.hold}") Duration hold,
			@Value("${sales.grace}") Duration grace) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.hold = hold;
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
			if (!(NestedExceptionUtils.getMostSpecificCause(e) instanceof java.sql.SQLException sql
					&& "55P03".equals(sql.getSQLState()))) {
				throw e;
			}
			return tx.execute(s -> placeOnce(customerId, eventId, seatIds));
		}
	}

	/** Statement for statement the Order creation of #23, in READ COMMITTED; any rejection rolls all of it back. */
	private Order placeOnce(long customerId, long eventId, List<Long> seatIds) {
		jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();

		jdbc.sql("""
				WITH expired AS (
				    UPDATE orders SET status = 'EXPIRED'
				    WHERE customer_id = :customer AND event_id = :event AND status = 'PENDING'
				      AND expires_at + make_interval(secs => :grace) <= now()
				    RETURNING id),
				freed AS (
				    UPDATE seats SET order_id = NULL, claimed_until = NULL
				    WHERE order_id IN (SELECT id FROM expired)
				    RETURNING id, old.order_id AS order_id)
				SELECT e.id, coalesce(array_agg(f.id ORDER BY f.id) FILTER (WHERE f.id IS NOT NULL), '{}') AS seat_ids, now() AS at
				FROM expired e LEFT JOIN freed f ON f.order_id = e.id GROUP BY e.id""")
			.param("customer", customerId)
			.param("event", eventId)
			.param("grace", grace.toSeconds())
			.query((rs, n) -> change(eventId, rs.getLong("id"), customerId, OrderStateChanged.Status.EXPIRED,
					List.of((Long[]) rs.getArray("seat_ids").getArray()), rs.getObject("at", OffsetDateTime.class).toInstant(), null))
			.list()
			.forEach(this::publish);

		var created = jdbc.sql("""
				INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
				SELECT :customer, id, 'PENDING', :count, now() + make_interval(secs => :hold)
				FROM events WHERE id = :event AND status = 'ON_SALE' AND now() < starts_at
				ON CONFLICT (customer_id, event_id) WHERE status = 'PENDING' DO NOTHING
				RETURNING id, expires_at, created_at""")
			.param("customer", customerId)
			.param("count", seatIds.size())
			.param("hold", hold.toSeconds())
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
