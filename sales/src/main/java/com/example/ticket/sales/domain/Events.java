package com.example.ticket.sales.domain;

import java.time.Instant;

/** Port for the Admin's writes to Events. */
public interface Events {

	/** The browse metadata and inventory of a new Event. */
	record NewEvent(String name, String description, String category, String venue, String city, Instant startsAt,
			Instant endsAt, int seatCap, int holdMinutes, boolean gated, int totalSeats) {
	}

	/** Creates an Upcoming Event with {@code totalSeats} Seats labelled 1 to {@code totalSeats}. */
	Event create(NewEvent event);

	/**
	 * Changes the status without locking out Order creation: placing and paying check the status in their own
	 * conditional statements, and the sweeper cancels any Pending Order left in a Cancelled Event.
	 *
	 * @throws NotFoundException when there is no such Event
	 * @throws IllegalArgumentException when {@code to} is not reachable from the current status
	 */
	Event changeStatus(long id, EventStatus to);
}
