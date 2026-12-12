package com.example.ticket.sales.domain;

import java.time.Instant;

/** A Ticket with what the Customer needs to read it: its Order, Event and Seat. */
public record Ticket(long id, long orderId, Instant orderCreatedAt, long eventId, String eventName, String venue,
		String city, Instant eventStartsAt, Order.Item seat, TicketStatus status, Instant purchasedAt) {
}
