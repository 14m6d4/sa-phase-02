package com.example.ticket.sales.adapter.persistence;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongFunction;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * The one writer of outbox rows, in the caller's transaction. Draws the row id (the payload's version), checks the
 * 12 MiB payload limit, and keeps the W3C {@code traceparent} of the current span (#39) so the relay continues the
 * request's trace into Kafka and catalogue. With {@code sales.freshness.enabled} it also records {@code source_xid} (#37).
 */
@Component
class OutboxWriter {

	static final int MAX_PAYLOAD_BYTES = 12 * 1024 * 1024;

	private final JdbcClient jdbc;
	private final String insert;
	private final Tracer tracer;
	private final Propagator propagator;

	OutboxWriter(JdbcClient jdbc, ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator,
			@Value("${sales.freshness.enabled:false}") boolean freshnessEnabled) {
		this.jdbc = jdbc;
		this.tracer = tracer.getIfAvailable();
		this.propagator = propagator.getIfAvailable();
		this.insert = freshnessEnabled
				? "INSERT INTO outbox (id, event_id, payload, traceparent, source_xid) VALUES (:id, :event, :payload, :traceparent, pg_current_xact_id())"
				: "INSERT INTO outbox (id, event_id, payload, traceparent) VALUES (:id, :event, :payload, :traceparent)";
	}

	/** Draws the next outbox row id in the caller's transaction and inserts the payload built with it. */
	void publish(long eventId, LongFunction<String> payload) {
		long id = jdbc.sql("SELECT nextval(pg_get_serial_sequence('outbox', 'id'))").query(Long.class).single();
		String json = payload.apply(id);
		requireWithinLimit(json);
		jdbc.sql(insert)
			.param("id", id)
			.param("event", eventId)
			.param("payload", json)
			.param("traceparent", traceparent())
			.update();
	}

	static void requireWithinLimit(String payload) {
		if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
			throw new IllegalArgumentException("outbox payload exceeds 12 MiB");
		}
	}

	private String traceparent() {
		TraceContext context = tracer == null || propagator == null ? null : tracer.currentTraceContext().context();
		if (context == null) {
			return null;
		}
		Map<String, String> carrier = new HashMap<>();
		propagator.inject(context, carrier, Map::put);
		return carrier.get("traceparent");
	}
}
