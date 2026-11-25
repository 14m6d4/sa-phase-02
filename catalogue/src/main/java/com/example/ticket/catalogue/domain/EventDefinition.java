package com.example.ticket.catalogue.domain;

import java.time.Instant;
import java.util.List;

public record EventDefinition(long eventId, long version, String name, String description, String category,
		String venue, String city, Instant startsAt, Instant endsAt, Status status, int maxSeatsPerUser,
		int holdDurationMinutes, int totalSeats, boolean gated, List<Zone> zones) {

	public enum Status {

		UPCOMING, ON_SALE, ENDED, CANCELLED

	}

	public record Zone(long id, String name, double price, List<Seat> seats) {
	}

	public record Seat(long id, int rowIndex, int seatNumber) {
	}

}
