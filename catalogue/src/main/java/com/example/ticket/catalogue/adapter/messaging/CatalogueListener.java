package com.example.ticket.catalogue.adapter.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderProjection;
import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies a sales record to both projections before its offset is acknowledged. A record that cannot be
 * parsed or validated throws, so the container retries it instead of skipping it.
 */
public class CatalogueListener {

	private final EventProjection events;

	private final OrderProjection orders;

	private final JsonMapper json;

	public CatalogueListener(EventProjection events, OrderProjection orders, JsonMapper json) {
		this.events = events;
		this.orders = orders;
		this.json = json;
	}

	@KafkaListener(topics = "${catalogue.kafka.topic:ticket.sales.events.v1}")
	public void onRecord(ConsumerRecord<String, String> record) {
		long key = eventId(record.key());
		String payload = record.value();
		if (payload == null || payload.isBlank()) {
			throw invalid(key, "empty payload");
		}
		JsonNode root;
		try {
			root = json.readTree(payload);
		}
		catch (RuntimeException e) {
			throw invalid(key, "unparseable payload", e);
		}
		if (root == null || !root.isObject()) {
			throw invalid(key, "payload is not a JSON object");
		}
		JsonNode type = root.get("type");
		if (type == null) {
			applyOrder(root, payload, key);
		}
		else if (!type.isString()) {
			throw invalid(key, "record type is not a string");
		}
		else if (EventSnapshot.TYPE.equals(type.asString())) {
			applySnapshot(root, payload, key);
		}
		else {
			throw invalid(key, "unknown record type " + type.asString());
		}
	}

	private void applySnapshot(JsonNode root, String payload, long key) {
		long eventId = positive(root, "eventId", key);
		if (eventId != key) {
			throw invalid(key, "eventId " + eventId + " does not match the key");
		}
		positive(root, "eventVersion", key);
		text(root, "name", key);
		text(root, "venue", key);
		text(root, "startsAt", key);
		text(root, "endsAt", key);
		number(root, "maxSeatsPerUser", key);
		number(root, "holdDurationMinutes", key);
		number(root, "totalSeats", key);
		bool(root, "gated", key);
		JsonNode zones = required(root, "zones", key);
		if (!zones.isArray()) {
			throw invalid(key, "zones is not an array");
		}
		JsonNode status = required(root, "status", key);
		if (!status.isString()) {
			throw invalid(key, "status is not a string");
		}
		EventSnapshot snapshot;
		try {
			snapshot = EventSnapshot.fromJson(payload);
		}
		catch (RuntimeException e) {
			throw invalid(key, "invalid Event snapshot", e);
		}
		if (snapshot.status() == null) {
			throw invalid(key, "event status is missing");
		}
		int seats = 0;
		for (EventSnapshot.Zone zone : snapshot.zones()) {
			if (zone == null || zone.id() <= 0 || zone.name() == null || zone.name().isBlank()
					|| zone.seats() == null) {
				throw invalid(key, "invalid Zone");
			}
			for (EventSnapshot.Seat seat : zone.seats()) {
				if (seat == null || seat.id() <= 0 || seat.rowIndex() <= 0 || seat.seatNumber() <= 0) {
					throw invalid(key, "invalid Seat");
				}
			}
			seats += zone.seats().size();
		}
		if (seats != snapshot.totalSeats()) {
			throw invalid(key, "totalSeats does not match the Zone Seats");
		}
		events.apply(new EventDefinition(snapshot.eventId(), snapshot.eventVersion(), snapshot.name(),
				snapshot.description(), snapshot.category(), snapshot.venue(), snapshot.city(), snapshot.startsAt(),
				snapshot.endsAt(), EventDefinition.Status.valueOf(snapshot.status().name()),
				snapshot.maxSeatsPerUser(), snapshot.holdDurationMinutes(), snapshot.totalSeats(), snapshot.gated(),
				snapshot.zones()
					.stream()
					.map(zone -> new EventDefinition.Zone(zone.id(), zone.name(), zone.price(),
							zone.seats()
								.stream()
								.map(seat -> new EventDefinition.Seat(seat.id(), seat.rowIndex(), seat.seatNumber()))
								.toList()))
					.toList()));
	}

	private void applyOrder(JsonNode root, String payload, long key) {
		long eventId = positive(root, "eventId", key);
		if (eventId != key) {
			throw invalid(key, "eventId " + eventId + " does not match the key");
		}
		positive(root, "eventVersion", key);
		positive(root, "orderId", key);
		positive(root, "customerId", key);
		text(root, "occurredAt", key);
		JsonNode statusNode = required(root, "status", key);
		if (!statusNode.isString()) {
			throw invalid(key, "status is not a string");
		}
		OrderStateChanged.Status status;
		try {
			status = OrderStateChanged.Status.valueOf(statusNode.asString());
		}
		catch (IllegalArgumentException e) {
			throw invalid(key, "unknown status " + statusNode.asString(), e);
		}
		JsonNode seatIds = required(root, "seatIds", key);
		if (!seatIds.isArray()) {
			throw invalid(key, "seatIds is not an array");
		}
		for (JsonNode seat : seatIds.values()) {
			if (!seat.isNumber() || seat.asLong() <= 0) {
				throw invalid(key, "seatIds contains an invalid Seat id");
			}
		}
		JsonNode claimedUntil = root.get("claimedUntil");
		if (status == OrderStateChanged.Status.PENDING) {
			if (claimedUntil != null && claimedUntil.isNull()) {
				throw invalid(key, "a Pending record has a present but null claimedUntil");
			}
			if (claimedUntil != null && !claimedUntil.isString()) {
				throw invalid(key, "claimedUntil is not a string");
			}
		}
		else if (claimedUntil != null && !claimedUntil.isNull()) {
			throw invalid(key, "only a Pending record carries claimedUntil");
		}
		OrderStateChanged change;
		try {
			change = OrderStateChanged.fromJson(payload);
		}
		catch (RuntimeException e) {
			throw invalid(key, "invalid Order change", e);
		}
		orders.apply(new OrderChange(change.eventId(), change.eventVersion(), change.orderId(),
				OrderChange.Status.valueOf(change.status().name()), change.seatIds(), change.claimedUntil()));
	}

	private static long eventId(String key) {
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("record key is empty");
		}
		try {
			long eventId = Long.parseLong(key);
			if (eventId <= 0) {
				throw new IllegalArgumentException("record key is not a positive Event id: " + key);
			}
			return eventId;
		}
		catch (NumberFormatException e) {
			throw new IllegalArgumentException("record key is not an Event id: " + key, e);
		}
	}

	private static JsonNode required(JsonNode root, String field, long key) {
		JsonNode value = root.get(field);
		if (value == null || value.isNull()) {
			throw invalid(key, field + " is missing");
		}
		return value;
	}

	private static long positive(JsonNode root, String field, long key) {
		JsonNode value = required(root, field, key);
		if (!value.isNumber() || value.asLong() <= 0) {
			throw invalid(key, field + " is not a positive number");
		}
		return value.asLong();
	}

	private static long number(JsonNode root, String field, long key) {
		JsonNode value = required(root, field, key);
		if (!value.isNumber()) {
			throw invalid(key, field + " is not a number");
		}
		return value.asLong();
	}

	private static String text(JsonNode root, String field, long key) {
		JsonNode value = required(root, field, key);
		if (!value.isString() || value.asString().isBlank()) {
			throw invalid(key, field + " is not a non-empty string");
		}
		return value.asString();
	}

	private static boolean bool(JsonNode root, String field, long key) {
		JsonNode value = required(root, field, key);
		if (!value.isBoolean()) {
			throw invalid(key, field + " is not a boolean");
		}
		return value.asBoolean();
	}

	private static IllegalArgumentException invalid(long key, String reason) {
		return new IllegalArgumentException("event " + key + ": " + reason);
	}

	private static IllegalArgumentException invalid(long key, String reason, Throwable cause) {
		return new IllegalArgumentException("event " + key + ": " + reason, cause);
	}

}
