package com.example.ticket.events;

import java.time.Instant;
import java.util.List;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sales publishes one per Order state change (placed, paid, expired, cancelled), in the transaction
 * that makes the change. Kafka partitions by {@link #partitionKey()}, so the changes of one Event
 * arrive in the order the outbox relay publishes them. {@code eventVersion} is the id of the change's
 * outbox row, taken from one global sequence: unique and increasing across all Events, but not
 * commit-ordered, since two transactions can commit out of id order. A consumer must not drop a change
 * only because its version is lower than one it has already applied.
 *
 * <p>Compatibility rule: a later version may add fields, never rename, remove or retype one; a
 * consumer ignores fields it does not know. The fixtures in {@code src/test/resources} pin this.
 */
public record OrderStateChanged(long eventId, long eventVersion, long orderId, long customerId, Status status,
		List<Long> seatIds, Instant occurredAt) {

	public enum Status {
		PENDING, PAID, EXPIRED, CANCELLED
	}

	private static final JsonMapper JSON = JsonMapper.builder()
		.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
		.build();

	public String partitionKey() {
		return Long.toString(eventId);
	}

	public static String toJson(OrderStateChanged event) {
		return JSON.writeValueAsString(event);
	}

	public static OrderStateChanged fromJson(String json) {
		return JSON.readValue(json, OrderStateChanged.class);
	}
}
