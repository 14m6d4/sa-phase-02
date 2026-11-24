package com.example.ticket.sales.adapter.messaging;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes committed outbox rows to Kafka. One Event lane per transaction, at most 100 rows, with
 * the Event id as the record key. At-least-once: a crash after the broker acknowledgement and before
 * the database commit publishes the same rows again.
 */
public class OutboxRelay {

	private static final int MAX_ROWS = 100;

	private static final int MAX_EVENTS = 16;

	/*
	 * Sales reserves the negative half of the one-bigint advisory lock space for Event relay lanes.
	 * Event ids are positive, so this mapping is injective and cannot collide with a nonnegative lock.
	 */
	private static final long EVENT_LANE_BASE = Long.MIN_VALUE;

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final KafkaTemplate<String, String> kafka;

	private final String topic;

	private final Duration pollBudget;

	public OutboxRelay(JdbcClient jdbc, PlatformTransactionManager transactions, KafkaTemplate<?, ?> kafka, String topic,
			Duration pollBudget) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(transactions);
		@SuppressWarnings("unchecked")
		KafkaTemplate<String, String> typed = (KafkaTemplate<String, String>) kafka;
		this.kafka = typed;
		this.topic = topic;
		this.pollBudget = pollBudget;
	}

	public void poll() {
		transactions.executeWithoutResult(status -> relayOneEvent());
	}

	private void relayOneEvent() {
		jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
		long deadline = System.nanoTime() + pollBudget.toNanos();
		List<Long> candidates = candidates();
		for (long eventId : candidates) {
			Boolean acquired = jdbc.sql("SELECT pg_try_advisory_xact_lock(:lane)")
				.param("lane", lane(eventId))
				.query(Boolean.class)
				.single();
			if (!Boolean.TRUE.equals(acquired)) {
				continue;
			}
			publish(eventId, deadline);
			return;
		}
	}

	private List<Long> candidates() {
		return jdbc.sql("""
				SELECT event_id FROM outbox
				WHERE published_at IS NULL
				GROUP BY event_id
				ORDER BY min(id)
				LIMIT :limit
				""").param("limit", MAX_EVENTS).query(Long.class).list();
	}

	private void publish(long eventId, long deadline) {
		List<Row> rows = jdbc.sql("""
				SELECT id, payload FROM outbox
				WHERE event_id = :event AND published_at IS NULL
				ORDER BY id
				LIMIT :limit
				FOR UPDATE SKIP LOCKED
				""")
			.param("event", eventId)
			.param("limit", MAX_ROWS)
			.query((rs, row) -> new Row(rs.getLong("id"), rs.getString("payload")))
			.list();

		List<Long> acknowledged = new ArrayList<>();
		for (Row row : rows) {
			if (Thread.currentThread().isInterrupted()) {
				throw new IllegalStateException("interrupted while publishing outbox");
			}
			if (System.nanoTime() >= deadline) {
				break;
			}
			try {
				kafka.send(topic, Long.toString(eventId), row.payload()).get();
				acknowledged.add(row.id());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("interrupted while publishing outbox", e);
			}
			catch (ExecutionException | KafkaException e) {
				break;
			}
		}

		if (!acknowledged.isEmpty()) {
			jdbc.sql("""
					UPDATE outbox SET published_at = now()
					WHERE id = ANY(:ids) AND published_at IS NULL
					""").param("ids", acknowledged.toArray(Long[]::new)).update();
		}
	}

	private static long lane(long eventId) {
		return EVENT_LANE_BASE | eventId;
	}

	private record Row(long id, String payload) {
	}
}
