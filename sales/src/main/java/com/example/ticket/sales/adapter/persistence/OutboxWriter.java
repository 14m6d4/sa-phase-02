package com.example.ticket.sales.adapter.persistence;

import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * The one writer of outbox rows, in the caller's transaction. Each row keeps the W3C {@code traceparent} of the
 * current span (#39), so the relay, which publishes later from its own poll, continues the request's trace into Kafka
 * and catalogue. With {@code sales.freshness.enabled} it also records the writing transaction's id (#37).
 */
@Component
class OutboxWriter {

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

	/** {@code id} is the row id taken from the outbox sequence beforehand; it is the payload's version. */
	void write(long id, long eventId, String payload) {
		jdbc.sql(insert)
			.param("id", id)
			.param("event", eventId)
			.param("payload", payload)
			.param("traceparent", traceparent())
			.update();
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
