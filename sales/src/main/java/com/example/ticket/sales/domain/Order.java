package com.example.ticket.sales.domain;

import java.time.Instant;
import java.util.List;

/** {@code paidAt} is null unless the Order is Paid. */
public record Order(long id, long customerId, long eventId, String eventName, OrderStatus status, List<Long> seatIds,
		Instant expiresAt, Instant createdAt, Instant paidAt) {
}
