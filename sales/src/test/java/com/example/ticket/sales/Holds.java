package com.example.ticket.sales;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Moves an Order's Hold into the past, as the clock would. A bean of {@link TestcontainersConfiguration}. */
public class Holds {

	private final JdbcClient jdbc;

	private final Duration grace;

	Holds(JdbcClient jdbc, @Value("${sales.grace}") Duration grace) {
		this.jdbc = jdbc;
		this.grace = grace;
	}

	/**
	 * Ends the Order's Hold {@code ago} (whole seconds) before now; the claims of its unsold Seats end with its Grace,
	 * as placing the Order set them.
	 */
	public void lapse(long orderId, Duration ago) {
		jdbc.sql("UPDATE orders SET expires_at = now() - make_interval(secs => :ago) WHERE id = :o")
			.param("ago", ago.toSeconds()).param("o", orderId).update();
		jdbc.sql("""
				UPDATE seats SET claimed_until = (SELECT expires_at FROM orders WHERE id = :o) + make_interval(secs => :grace)
				WHERE order_id = :o AND claimed_until <> 'infinity'""")
			.param("o", orderId).param("grace", grace.toSeconds()).update();
	}
}
