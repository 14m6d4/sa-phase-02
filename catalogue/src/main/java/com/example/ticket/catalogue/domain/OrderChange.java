package com.example.ticket.catalogue.domain;

import java.time.Instant;
import java.util.List;

public record OrderChange(long eventId, long eventVersion, long orderId, Status status, List<Long> seatIds,
		Instant claimedUntil) {

	public enum Status {

		PENDING, PAID, EXPIRED, CANCELLED

	}

}
