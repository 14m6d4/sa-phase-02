package com.example.ticket.sales.domain;

import java.util.Set;

public enum EventStatus {
	UPCOMING, ON_SALE, CANCELLED;

	/** The statuses an Admin may change an Event from to this one; changing to the same status is a no-op. */
	public Set<EventStatus> reachableFrom() {
		return switch (this) {
			case UPCOMING -> Set.of(UPCOMING);
			case ON_SALE -> Set.of(UPCOMING, ON_SALE);
			case CANCELLED -> Set.of(UPCOMING, ON_SALE, CANCELLED);
		};
	}
}
