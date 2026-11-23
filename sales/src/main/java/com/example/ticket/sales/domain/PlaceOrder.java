package com.example.ticket.sales.domain;

import java.util.List;

public class PlaceOrder {

	private final Orders orders;

	public PlaceOrder(Orders orders) {
		this.orders = orders;
	}

	public Order place(long customerId, long eventId, List<Long> seatIds) {
		if (seatIds.isEmpty() || seatIds.stream().distinct().count() != seatIds.size()) {
			throw new IllegalArgumentException("seatIds must be non-empty and distinct");
		}
		return orders.place(customerId, eventId, List.copyOf(seatIds));
	}
}
