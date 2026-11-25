package com.example.ticket.catalogue.adapter.persistence;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderProjection;

public class JdbcOrderProjection implements OrderProjection {

	private static final String UPSERT_ORDER = """
			INSERT INTO order_projection (event_id, order_id, status, claimed_until, version)
			VALUES (:event, :order, :status, :until, :version)
			ON CONFLICT (event_id, order_id) DO UPDATE
			SET status = EXCLUDED.status, claimed_until = EXCLUDED.claimed_until, version = EXCLUDED.version
			WHERE order_projection.version < EXCLUDED.version
			""";

	private static final String UPSERT_SEATS = """
			INSERT INTO seat_projection (event_id, seat_id, state, order_id, claimed_until, version)
			SELECT :event, s, :state, :order, :until, :version
			FROM (SELECT DISTINCT s FROM unnest(:seats) AS s) AS seats
			ON CONFLICT (event_id, seat_id) DO UPDATE
			SET state = EXCLUDED.state, order_id = EXCLUDED.order_id, claimed_until = EXCLUDED.claimed_until,
			    version = EXCLUDED.version
			WHERE seat_projection.version < EXCLUDED.version
			""";

	private static final String RECORD_REVISION = """
			INSERT INTO projection_revision (event_id, event_version)
			VALUES (:event, :version)
			ON CONFLICT (event_id, event_version) DO NOTHING
			""";

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final boolean freshnessEnabled;

	public JdbcOrderProjection(JdbcClient jdbc, PlatformTransactionManager transactions) {
		this(jdbc, transactions, false);
	}

	public JdbcOrderProjection(JdbcClient jdbc, PlatformTransactionManager transactions, boolean freshnessEnabled) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.freshnessEnabled = freshnessEnabled;
	}

	@Override
	public void apply(OrderChange change) {
		tx.executeWithoutResult(status -> {
			upsertOrder(change);
			if (!change.seatIds().isEmpty()) {
				upsertSeats(change);
				if (freshnessEnabled) {
					jdbc.sql(RECORD_REVISION)
						.param("event", change.eventId())
						.param("version", change.eventVersion())
						.update();
				}
			}
		});
	}

	private void upsertOrder(OrderChange change) {
		boolean pending = change.status() == OrderChange.Status.PENDING;
		jdbc.sql(UPSERT_ORDER)
			.param("event", change.eventId())
			.param("order", change.orderId())
			.param("status", change.status().name())
			.param("until", pending ? timestamp(change.claimedUntil()) : null, Types.TIMESTAMP_WITH_TIMEZONE)
			.param("version", change.eventVersion())
			.update();
	}

	private void upsertSeats(OrderChange change) {
		boolean pending = change.status() == OrderChange.Status.PENDING;
		boolean sold = change.status() == OrderChange.Status.PAID;
		jdbc.sql(UPSERT_SEATS)
			.param("event", change.eventId())
			.param("seats", change.seatIds().toArray(Long[]::new))
			.param("state", seatState(change.status()))
			.param("order", pending || sold ? change.orderId() : null, Types.BIGINT)
			.param("until", pending ? timestamp(change.claimedUntil()) : null, Types.TIMESTAMP_WITH_TIMEZONE)
			.param("version", change.eventVersion())
			.update();
	}

	private static String seatState(OrderChange.Status status) {
		return switch (status) {
			case PENDING -> "PENDING";
			case PAID -> "SOLD";
			case EXPIRED, CANCELLED -> "AVAILABLE";
		};
	}

	private static OffsetDateTime timestamp(Instant instant) {
		return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
