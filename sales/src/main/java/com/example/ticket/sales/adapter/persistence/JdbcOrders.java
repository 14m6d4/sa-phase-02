package com.example.ticket.sales.adapter.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.Orders;

@Repository
class JdbcOrders implements Orders {

	private final JdbcClient jdbc;
	private final Duration hold;
	private final Duration grace;

	JdbcOrders(JdbcClient jdbc, @Value("${sales.hold}") Duration hold, @Value("${sales.grace}") Duration grace) {
		this.jdbc = jdbc;
		this.hold = hold;
		this.grace = grace;
	}

	// ponytail: happy path only; "create orders with seat claim, pending slot and seat cap" adds
	// lock_timeout, the Pending slot, the Seat Cap, SKIP LOCKED ordering and the outbox row.
	@Override
	@Transactional
	public Order place(long customerId, long eventId, List<Long> seatIds) {
		var created = jdbc.sql("""
				INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
				SELECT :customer, id, 'PENDING', :count, now() + make_interval(secs => :hold)
				FROM events WHERE id = :event AND status = 'ON_SALE' AND now() < starts_at
				RETURNING id, expires_at""")
			.param("customer", customerId)
			.param("count", seatIds.size())
			.param("hold", hold.toSeconds())
			.param("event", eventId)
			.query((rs, n) -> new Created(rs.getLong("id"), rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
			.optional()
			.orElseThrow(() -> new OrderRejectedException("event is not on sale"));

		int claimed = jdbc.sql("""
				UPDATE seats SET order_id = :order,
				    claimed_until = (SELECT expires_at FROM orders WHERE id = :order) + make_interval(secs => :grace)
				WHERE event_id = :event AND id = ANY(:ids) AND (order_id IS NULL OR claimed_until < now())""")
			.param("order", created.id())
			.param("grace", grace.toSeconds())
			.param("event", eventId)
			.param("ids", seatIds.toArray(Long[]::new))
			.update();
		if (claimed < seatIds.size()) {
			TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
			throw new OrderRejectedException("a seat is already claimed");
		}
		return new Order(created.id(), customerId, eventId, OrderStatus.PENDING, seatIds, created.expiresAt());
	}

	private record Created(long id, Instant expiresAt) {
	}
}
