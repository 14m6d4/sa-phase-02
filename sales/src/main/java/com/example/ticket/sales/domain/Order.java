package com.example.ticket.sales.domain;

import java.time.Instant;
import java.util.List;

public record Order(long id, long customerId, long eventId, OrderStatus status, List<Long> seatIds, Instant expiresAt) {
}
