package com.example.ticket.sales.domain;

import java.time.Instant;

/** {@code seatCap} is the Seat Cap, {@code holdMinutes} the Hold length; {@code totalSeats} counts its Seats. */
public record Event(long id, String name, EventStatus status, Instant startsAt, int seatCap, int holdMinutes,
		boolean gated, int totalSeats) {
}
