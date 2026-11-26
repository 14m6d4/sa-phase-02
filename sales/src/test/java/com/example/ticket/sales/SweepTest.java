package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.Orders;

/** The sweeper's one pass, called directly; the scheduler only repeats it every second. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SweepTest {

	@Autowired
	Orders orders;

	@Autowired
	JdbcClient jdbc;

	long event;
	long seatA;
	long seatB;

	@BeforeEach
	void seed() {
		event = newEvent();
		seatA = newSeat("A1");
		seatB = newSeat("A2");
	}

	@Test
	void pendingOrderPastGraceBecomesExpiredAndFreesItsSeats() {
		long order = orders.place(1, event, List.of(seatA, seatB), false).id();
		lapse(order, "1 hour");
		orders.sweep();
		assertThat(statusOf(order)).isEqualTo("EXPIRED");
		assertThat(claimedBy(seatA)).isNull();
		assertThat(claimedBy(seatB)).isNull();
		assertThat(outbox()).last().satisfies(change -> {
			assertThat(change.orderId()).isEqualTo(order);
			assertThat(change.status()).isEqualTo(OrderStateChanged.Status.EXPIRED);
			assertThat(change.seatIds()).containsExactly(seatA, seatB);
			assertThat(change.claimedUntil()).isNull();
		});
	}

	@Test
	void pendingOrderWithinGraceStaysPending() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		lapse(order, "1 second");
		orders.sweep();
		assertThat(statusOf(order)).isEqualTo("PENDING");
		assertThat(claimedBy(seatA)).isEqualTo(order);
	}

	/** Moves the Order's Hold into the past by the given interval, as the clock would. */
	private void lapse(long orderId, String ago) {
		jdbc.sql("UPDATE orders SET expires_at = now() - CAST(:ago AS interval) WHERE id = :o")
			.param("ago", ago).param("o", orderId).update();
		jdbc.sql("""
				UPDATE seats SET claimed_until = (SELECT expires_at FROM orders WHERE id = :o) + interval '30 seconds'
				WHERE order_id = :o""").param("o", orderId).update();
	}

	private String statusOf(long orderId) {
		return jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", orderId).query(String.class).single();
	}

	private Long claimedBy(long seat) {
		return jdbc.sql("SELECT order_id FROM seats WHERE id = :s").param("s", seat)
			.query((rs, n) -> rs.getObject(1, Long.class)).list().getFirst();
	}

	private List<OrderStateChanged> outbox() {
		return jdbc.sql("SELECT payload FROM outbox WHERE event_id = :e ORDER BY id").param("e", event)
			.query(String.class).list().stream().map(OrderStateChanged::fromJson).toList();
	}

	private long newEvent() {
		return jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Test', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
	}

	private long newSeat(String label) {
		return jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, :l) RETURNING id")
			.param("e", event).param("l", label).query(Long.class).single();
	}
}
