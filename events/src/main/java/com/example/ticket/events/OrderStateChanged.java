package com.example.ticket.events;

import java.time.Instant;
import java.util.List;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sales publishes one per Order state change (placed, paid, expired, cancelled), in the transaction
 * that makes the change. Kafka partitions by {@link #partitionKey()}, so the changes of one Event
 * arrive in order; {@code eventVersion} is the Event's version, raised by every change of any of its
 * Orders, so a consumer drops a message whose version it has already applied.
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
