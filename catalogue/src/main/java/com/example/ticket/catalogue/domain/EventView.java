package com.example.ticket.catalogue.domain;

import java.time.Instant;

public record EventView(long id, String name, String description, String category, String venue, String city,
		Instant startsAt, Instant endsAt, EventDefinition.Status status, int maxSeatsPerUser,
		int holdDurationMinutes, int totalSeats, boolean gated) {
}
