package com.example.ticket.sales.adapter.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.AdmissionRequiredException;
import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderNotPendingException;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.Page;
import com.example.ticket.sales.domain.PageRequest;
import com.example.ticket.sales.domain.PaymentStartedException;
import com.example.ticket.sales.domain.PendingOrderExistsException;

@Repository
class JdbcOrders implements Orders {

	private final JdbcClient jdbc;
	private final WriteTransactions transactions;
	private final Duration grace;
	private final OutboxWriter outbox;

	/*
	 * The time rules of #23, each written once and on the database clock; every statement below is built from them.
	 * Unqualified, they read the orders or seats row of the statement they sit in. Bind :grace to sales.grace.
	 */

	/** When the Grace of an Order ends, and so the claimed_until of its Seats while it is Pending. */
	private static final String GRACE_END = "expires_at + make_interval(secs => :grace)";

	/** The Hold is running: payment may start and the Customer may cancel. */
	private static final String HOLD_RUNNING = "now() < expires_at";

	/** Within Grace: a payment that started within the Hold may still make the Order Paid. */
	private static final String WITHIN_GRACE = "now() < " + GRACE_END;

	/** A Pending Order whose Hold and grace have both passed: no payment can still complete it. */
	private static final String LAPSED = "status = 'PENDING' AND NOT (" + WITHIN_GRACE + ")";

	/** A Seat no live Order claims: never claimed, freed, or its claim has passed. */
	private static final String CLAIMABLE = "(order_id IS NULL OR claimed_until < now())";

	/**
	 * The Seat's claim is still running, so its Order may sell it. Not the complement of {@link #CLAIMABLE}: at
	 * claimed_until = now() a Seat is neither claimable nor still claimed.
	 */
	private static final String STILL_CLAIMED = "claimed_until > now()";

	/** The Order's status as of now: a Pending Order whose Hold has lapsed reads as Expired. */
	private static final String STATUS_NOW = "CASE WHEN o.status = 'PENDING' AND NOT (" + HOLD_RUNNING
			+ ") THEN 'EXPIRED' ELSE o.status END";

	/** Orders as the Customer reads them, one row each with its Seats; %s is the WHERE condition. */
	private static final String ORDER_ROWS = """
			SELECT o.id, o.event_id, e.name, o.expires_at, o.created_at, %s AS status,
			       coalesce(s.seat_ids, '{}') AS seat_ids,
			       coalesce(s.seat_labels, '{}') AS seat_labels,
			       p.updated_at AS paid_at
			FROM orders o JOIN events e ON e.id = o.event_id
			LEFT JOIN payments p ON p.order_id = o.id AND o.status = 'PAID'
			LEFT JOIN LATERAL (
			    SELECT array_agg(id ORDER BY id) AS seat_ids, array_agg(label ORDER BY id) AS seat_labels
			    FROM seats WHERE order_id = o.id
			) s ON true
			WHERE %%s""".formatted(STATUS_NOW);

	private static final int BATCH = 500;

	private static final int ORPHAN_BATCH = 100;

	private static final String ORPHAN_LEASE = "2 minutes";

	private static final String NO_SUCH_ORDER = "no such order";

	JdbcOrders(JdbcClient jdbc, WriteTransactions transactions, @Value("${sales.grace}") Duration grace,
			OutboxWriter outbox) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		if (grace.toNanosPart() != 0) {
			throw new IllegalArgumentException("sales.grace must be whole seconds: the statements bind it in seconds");
		}
		this.grace = grace;
		this.outbox = outbox;
	}

	/**
	 * The Order creation of #23, retried once in a new transaction when a lock outlives lock_timeout. The lock
	 * is the Pending slot of an overlapping double click (or the sweeper on the lapsed Order): the uncommitted
	 * first click is invisible to a read, so only waiting on the slot again shows its outcome, its Order id
	 * (409) or a free slot if it rolled back. A second timeout answers 409 busy.
	 */
	@Override
	public Order place(long customerId, long eventId, List<Long> seatIds, boolean admitted) {
		try {
			return transactions.execute(s -> placeOnce(customerId, eventId, seatIds, admitted));
		}
		catch (CannotAcquireLockException e) {
			return transactions.execute(s -> placeOnce(customerId, eventId, seatIds, admitted));
		}
	}

	/** Statement for statement the Order creation of #23, in READ COMMITTED; any rejection rolls all of it back. */
	private Order placeOnce(long customerId, long eventId, List<Long> seatIds, boolean admitted) {
		end(OrderStatus.EXPIRED, "customer_id = :customer AND event_id = :event AND " + LAPSED,
				Map.of("customer", customerId, "event", eventId));

		var created = jdbc.sql("""
				INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
				SELECT :customer, id, 'PENDING', :count, now() + make_interval(mins => hold_minutes)
				FROM events WHERE id = :event AND status = 'ON_SALE' AND now() < starts_at AND (NOT gated OR :admitted)
				ON CONFLICT (customer_id, event_id) WHERE status = 'PENDING' DO NOTHING
				RETURNING id, expires_at, created_at, %s AS claimed_until""".formatted(GRACE_END))
			.param("customer", customerId)
			.param("count", seatIds.size())
			.param("event", eventId)
			.param("admitted", admitted)
			.param("grace", grace.toSeconds())
			.query((rs, n) -> new Created(rs.getLong("id"), instant(rs, "expires_at"), instant(rs, "created_at"),
					instant(rs, "claimed_until")))
			.optional()
			.orElseThrow(() -> rejectSlot(customerId, eventId, admitted));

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
		List<ClaimedSeat> locked = jdbc.sql("""
				SELECT id, label FROM seats
				WHERE event_id = :event AND id = ANY(:ids) AND %s
				ORDER BY id FOR UPDATE SKIP LOCKED""".formatted(CLAIMABLE))
			.param("event", eventId)
			.param("ids", seatIds.toArray(Long[]::new))
			.query((rs, n) -> new ClaimedSeat(rs.getLong("id"), rs.getString("label")))
			.list();
		if (locked.size() < seatIds.size()) {
			throw rejectClaim(eventId, seatIds);
		}
		List<Long> lockedIds = locked.stream().map(ClaimedSeat::id).toList();
		jdbc.sql("UPDATE seats SET order_id = :order, claimed_until = :until WHERE id = ANY(:ids)")
			.param("order", created.id())
			.param("until", created.claimedUntil().atOffset(ZoneOffset.UTC))
			.param("ids", lockedIds.toArray(Long[]::new))
			.update();
		publish(eventId, created.id(), customerId, OrderStateChanged.Status.PENDING, lockedIds,
				created.createdAt(), created.claimedUntil());
		List<Order.Item> items = locked.stream().map(seat -> Order.Item.fromSeat(seat.id(), seat.label())).toList();
		return new Order(created.id(), customerId, eventId, event.name(), OrderStatus.PENDING, items, created.expiresAt(),
				created.createdAt(), null);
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
				batch = transactions.execute(s -> end(status, where, Map.of()));
			}
			catch (CannotAcquireLockException e) {
				return drained; // a Seat held past lock_timeout: the next second retries this batch
			}
			drained += batch;
		}
		while (batch == BATCH);
		return drained;
	}

	@Override
	public Optional<Order> find(long customerId, long orderId) {
		return jdbc.sql(ORDER_ROWS.formatted("o.id = :order AND o.customer_id = :customer"))
			.param("order", orderId)
			.param("customer", customerId)
			.query((rs, n) -> order(rs, customerId))
			.optional();
	}

	/** Two statements: the count, then the page. */
	@Override
	public Page<Order> mine(long customerId, OrderStatus status, PageRequest page) {
		String where = "o.customer_id = :customer AND (CAST(:status AS text) IS NULL OR " + STATUS_NOW + " = :status)";
		String statusName = status == null ? null : status.name();
		long total = jdbc.sql("SELECT count(*) FROM orders o WHERE " + where)
			.param("customer", customerId)
			.param("status", statusName)
			.query(Long.class)
			.single();
		List<Order> content = jdbc.sql(ORDER_ROWS.formatted(where)
				+ " ORDER BY o.created_at DESC, o.id DESC LIMIT :limit OFFSET :offset")
			.param("customer", customerId)
			.param("status", statusName)
			.param("limit", page.size())
			.param("offset", page.offset())
			.query((rs, n) -> order(rs, customerId))
			.list();
		return new Page<>(content, total, page);
	}

	private static Order order(ResultSet rs, long customerId) throws SQLException {
		Long[] seatIds = (Long[]) rs.getArray("seat_ids").getArray();
		String[] seatLabels = (String[]) rs.getArray("seat_labels").getArray();
		List<Order.Item> items = new ArrayList<>(seatIds.length);
		for (int i = 0; i < seatIds.length; i++) {
			items.add(Order.Item.fromSeat(seatIds[i], seatLabels[i]));
		}
		return new Order(rs.getLong("id"), customerId, rs.getLong("event_id"), rs.getString("name"),
				OrderStatus.valueOf(rs.getString("status")), items,
				instant(rs, "expires_at"), instant(rs, "created_at"),
				rs.getObject("paid_at", OffsetDateTime.class) == null ? null : instant(rs, "paid_at"));
	}

	@Override
	public boolean startPayment(long customerId, long orderId) {
		return transactions.execute(s -> {
			jdbc.sql("""
					INSERT INTO payments (order_id, status)
					SELECT o.id, 'STARTED' FROM orders o JOIN events e ON e.id = o.event_id
					WHERE o.id = :order AND o.customer_id = :customer AND o.status = 'PENDING' AND %s
					  AND e.status = 'ON_SALE' AND now() < e.starts_at
					FOR SHARE OF o
					ON CONFLICT DO NOTHING""".formatted(HOLD_RUNNING))
				.param("order", orderId)
				.param("customer", customerId)
				.update();
			var state = jdbc.sql("""
					SELECT o.status, p.status AS payment FROM orders o LEFT JOIN payments p ON p.order_id = o.id
					WHERE o.id = :order AND o.customer_id = :customer""")
				.param("order", orderId)
				.param("customer", customerId)
				.query((rs, n) -> new PaymentState(OrderStatus.valueOf(rs.getString("status")),
						rs.getString("payment") == null ? null : PaymentStatus.valueOf(rs.getString("payment"))))
				.optional()
				.orElseThrow(() -> new NotFoundException(NO_SUCH_ORDER));
			if (state.orderStatus() == OrderStatus.PAID) {
				return false;
			}
			if (state.orderStatus() == OrderStatus.PENDING && state.paymentStatus() != null
					&& state.paymentStatus() != PaymentStatus.VOIDED) {
				return true; // this call's row, or a parallel or earlier pay's: the same key charges once
			}
			throw new OrderNotPendingException();
		});
	}

	@Override
	public boolean completePayment(long orderId) {
		return transactions.execute(s -> {
			var paid = jdbc.sql("""
					UPDATE orders o SET status = 'PAID' FROM events e
					WHERE o.id = :order AND e.id = o.event_id AND o.status = 'PENDING'
					  AND %s AND e.status = 'ON_SALE'
					RETURNING o.event_id, o.customer_id, o.seat_count, now() AS at""".formatted(WITHIN_GRACE))
				.param("order", orderId)
				.param("grace", grace.toSeconds())
				.query((rs, n) -> new Paid(rs.getLong("event_id"), rs.getLong("customer_id"), rs.getInt("seat_count"),
						instant(rs, "at")))
				.optional();
			if (paid.isEmpty()) {
				// a parallel pay of the same key made it Paid: nothing to void
				return jdbc.sql("SELECT status = 'PAID' FROM orders WHERE id = :order").param("order", orderId)
					.query(Boolean.class).single();
			}
			List<Long> sold = jdbc.sql("""
					UPDATE seats SET claimed_until = 'infinity'
					WHERE order_id = :order AND %s RETURNING id""".formatted(STILL_CLAIMED))
				.param("order", orderId)
				.query(Long.class)
				.list();
			int issued = sold.size() < paid.get().seatCount() ? 0 : jdbc.sql("""
					INSERT INTO tickets (order_id, seat_id) SELECT :order, unnest(:seats)
					ON CONFLICT (seat_id) WHERE status = 'VALID' DO NOTHING""")
				.param("order", orderId)
				.param("seats", sold.toArray(Long[]::new))
				.update();
			int captured = issued < paid.get().seatCount() ? 0 : jdbc.sql("""
					UPDATE payments SET status = 'CAPTURED', updated_at = now()
					WHERE order_id = :order AND status IN ('STARTED', 'CAPTURED')""")
				.param("order", orderId)
				.update();
			if (captured == 0) {
				s.setRollbackOnly();
				return false;
			}
			publish(paid.get().eventId(), orderId, paid.get().customerId(), OrderStateChanged.Status.PAID,
					sold.stream().sorted().toList(), paid.get().at(), null);
			return true;
		});
	}

	/**
	 * Records a voided charge. A payment row locked past lock_timeout stays unsettled: the orphan-charge voider voids
	 * it again with the same key and records it, so the caller is not failed over a charge that is already voided.
	 */
	@Override
	public void paymentVoided(long orderId) {
		try {
			transactions.executeWithoutResult(s -> jdbc
				.sql("UPDATE payments SET status = 'VOIDED', updated_at = now() WHERE order_id = :order AND status <> 'VOIDED'")
				.param("order", orderId)
				.update());
		}
		catch (CannotAcquireLockException e) {
			// left for the orphan-charge voider
		}
	}

	/**
	 * Locks the Order with its payment, so a Paid transaction committed after this scan is seen (the Order is
	 * re-checked) and one under way is skipped, then leases the payments for {@value #ORPHAN_LEASE} and commits:
	 * the provider is called outside the transaction, and other passes skip a leased payment. The lease outlasts
	 * {@value #ORPHAN_BATCH} provider calls, each bounded by the provider timeout.
	 */
	@Override
	public List<Long> claimOrphanCharges() {
		return transactions.execute(s -> {
			return jdbc.sql("""
					UPDATE payments SET voiding_until = now() + interval '%s' WHERE order_id IN (
					    SELECT p.order_id FROM payments p JOIN orders o ON o.id = p.order_id
					    WHERE p.status IN ('STARTED', 'CAPTURED') AND o.status <> 'PAID'
					      AND NOT (%s)
					      AND (p.voiding_until IS NULL OR p.voiding_until < now())
					    ORDER BY p.order_id LIMIT %d FOR UPDATE OF p, o SKIP LOCKED)
					RETURNING order_id""".formatted(ORPHAN_LEASE, WITHIN_GRACE, ORPHAN_BATCH))
				.param("grace", grace.toSeconds())
				.query(Long.class)
				.list();
		});
	}

	/**
	 * Locks the Order first, then looks for its payment in a later statement: a payment start holds the Order
	 * FOR SHARE until it commits, so the payments row it wrote is visible to that later statement (READ COMMITTED
	 * takes a new snapshot per statement).
	 */
	@Override
	public void cancel(long customerId, long orderId) {
		transactions.executeWithoutResult(s -> {
			jdbc.sql("SELECT id FROM orders WHERE id = :order AND customer_id = :customer FOR UPDATE")
				.param("order", orderId)
				.param("customer", customerId)
				.query(Long.class)
				.optional()
				.orElseThrow(() -> new NotFoundException(NO_SUCH_ORDER));
			if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM payments WHERE order_id = :order)").param("order", orderId)
				.query(Boolean.class).single()) {
				throw new PaymentStartedException();
			}
			if (end(OrderStatus.CANCELLED, "id = :order AND " + HOLD_RUNNING, Map.of("order", orderId)) == 0) {
				throw new OrderNotPendingException();
			}
		});
	}

	/**
	 * Ends the Pending Orders matching {@code where} with {@code status}, frees their Seats and writes their
	 * outbox rows, in the caller's transaction. Returns how many it ended.
	 */
	private int end(OrderStatus status, String where, Map<String, Object> params) {
		record Ended(long eventId, long orderId, long customerId, List<Long> seatIds, Instant at) {
		}
		List<Ended> ended = jdbc.sql("""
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
			.query((rs, n) -> new Ended(rs.getLong("event_id"), rs.getLong("id"), rs.getLong("customer_id"),
					List.of((Long[]) rs.getArray("seat_ids").getArray()), instant(rs, "at")))
			.list();
		var outboxStatus = OrderStateChanged.Status.valueOf(status.name());
		ended.forEach(row -> publish(row.eventId(), row.orderId(), row.customerId(), outboxStatus, row.seatIds(),
				row.at(), null));
		return ended.size();
	}

	/**
	 * No row inserted: the Customer already has a Pending Order here, the Event does not exist (404), it is gated
	 * and the Customer is not admitted (403), or it is not On Sale. Asked only after the insert failed, so the placed
	 * Order pays for no extra query.
	 */
	private RuntimeException rejectSlot(long customerId, long eventId, boolean admitted) {
		return jdbc.sql("SELECT id FROM orders WHERE customer_id = :customer AND event_id = :event AND status = 'PENDING'")
			.param("customer", customerId)
			.param("event", eventId)
			.query(Long.class)
			.optional()
			.<RuntimeException>map(PendingOrderExistsException::new)
			.orElseGet(() -> jdbc.sql("SELECT gated FROM events WHERE id = :event").param("event", eventId)
				.query(Boolean.class).optional()
				.<RuntimeException>map(gated -> gated && !admitted ? new AdmissionRequiredException()
						: new OrderRejectedException("event is not on sale"))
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
	private void publish(long eventId, long orderId, long customerId, OrderStateChanged.Status status,
			List<Long> seatIds, Instant at, Instant claimedUntil) {
		outbox.publish(eventId, version -> OrderStateChanged.toJson(
				new OrderStateChanged(eventId, version, orderId, customerId, status, seatIds, at, claimedUntil)));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		return rs.getObject(column, OffsetDateTime.class).toInstant();
	}

	private enum PaymentStatus {
		STARTED, CAPTURED, VOIDED
	}

	private record PaymentState(OrderStatus orderStatus, PaymentStatus paymentStatus) {
	}

	private record Paid(long eventId, long customerId, int seatCount, Instant at) {
	}

	private record EventRow(String name, boolean withinCap) {
	}

	private record Created(long id, Instant expiresAt, Instant createdAt, Instant claimedUntil) {
	}

	private record ClaimedSeat(long id, String label) {
	}
}
