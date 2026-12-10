package com.example.ticket.sales.domain;

import java.time.Instant;
import java.util.List;

/** Port for the Admin's management of Events. */
public interface Events {

	/** The browse metadata and inventory of a new Event. */
	record NewEvent(String name, String description, String category, String venue, String city, Instant startsAt,
			Instant endsAt, int seatCap, int holdMinutes, boolean gated, int totalSeats) {

		public NewEvent {
			if (startsAt == null || endsAt == null) {
				throw new IllegalArgumentException("startsAt and endsAt are required");
			}
			if (!endsAt.isAfter(startsAt)) {
				throw new IllegalArgumentException("endsAt must be after startsAt");
			}
		}
	}

	/** Bounded filter and page parameters for the Admin Event list (S4). */
	record EventQuery(String search, EventStatus status, int page, int size) {

		public static final int MAX_PAGE_SIZE = 100;

		public EventQuery {
			if (page < 0) {
				throw new IllegalArgumentException("page must be zero or greater");
			}
			if (size < 1 || size > MAX_PAGE_SIZE) {
				throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
			}
		}
	}

	/** One page of Events for the Admin API. */
	record EventPage(List<Event> content, long totalElements, int totalPages, int size, int number) {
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

	/** Returns one page of Events matching {@code query}, any status, in deterministic order. */
	EventPage list(EventQuery query);
}
