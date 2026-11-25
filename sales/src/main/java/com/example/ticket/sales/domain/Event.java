package com.example.ticket.sales.domain;

import java.time.Instant;

/** {@code seatCap} is the Seat Cap, {@code holdMinutes} the Hold length; {@code totalSeats} counts its Seats. */
public record Event(long id, String name, String description, String category, String venue, String city,
		EventStatus status, Instant startsAt, Instant endsAt, int seatCap, int holdMinutes, boolean gated,
		int totalSeats) {
}
