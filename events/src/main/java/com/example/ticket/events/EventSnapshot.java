package com.example.ticket.events;

import java.time.Instant;
import java.util.List;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * One complete Event definition: the public Event fields and its Zones and Seats, without
 * availability. Sales publishes one in the transaction that creates the Event or changes its
 * status. {@code eventVersion} is the id of that change's outbox row, from the same global
 * sequence as {@link OrderStateChanged}.
 *
 * <p>Compatibility rule: a later version may add fields, never rename, remove or retype one; a
 * consumer ignores fields it does not know. The fixtures in {@code src/test/resources} pin this.
 */
public record EventSnapshot(String type, long eventId, long eventVersion, String name, String description,
		String category, String venue, String city, Instant startsAt, Instant endsAt, Status status,
		int maxSeatsPerUser, int holdDurationMinutes, int totalSeats, boolean gated, List<Zone> zones) {

	public static final String TYPE = "event-snapshot";

	public enum Status {
		UPCOMING, ON_SALE, ENDED, CANCELLED
	}

	private static final JsonMapper JSON = JsonMapper.builder()
		.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
		.build();

	public EventSnapshot(long eventId, long eventVersion, String name, String description, String category,
			String venue, String city, Instant startsAt, Instant endsAt, Status status, int maxSeatsPerUser,
			int holdDurationMinutes, int totalSeats, boolean gated, List<Zone> zones) {
		this(TYPE, eventId, eventVersion, name, description, category, venue, city, startsAt, endsAt, status,
				maxSeatsPerUser, holdDurationMinutes, totalSeats, gated, zones);
	}

	public String partitionKey() {
		return Long.toString(eventId);
	}

	public static String toJson(EventSnapshot event) {
		return JSON.writeValueAsString(event);
	}

	public static EventSnapshot fromJson(String json) {
		return JSON.readValue(json, EventSnapshot.class);
	}

	public record Zone(long id, String name, double price, List<Seat> seats) {
	}

	public record Seat(long id, int rowIndex, int seatNumber) {
	}
}
