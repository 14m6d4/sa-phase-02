package com.example.ticket.sales.domain;

import java.util.List;

public class PlaceOrder {

	private final Orders orders;
	private final Admissions admissions;

	public PlaceOrder(Orders orders, Admissions admissions) {
		this.orders = orders;
		this.admissions = admissions;
	}

	/**
	 * The admission token is checked here, before the transaction (#23); whether the Event needs one is decided with
	 * the Pending slot.
	 *
	 * @param admissionToken the Waiting Room's token, or null
	 * @throws AdmissionRequiredException when the Event is gated and the token does not admit this Customer to it
	 */
	public Order place(long customerId, long eventId, List<Long> seatIds, String admissionToken) {
		if (seatIds.isEmpty() || seatIds.stream().distinct().count() != seatIds.size()) {
			throw new IllegalArgumentException("seatIds must be non-empty and distinct");
		}
		boolean admitted = admissionToken != null && admissions.admits(admissionToken, customerId, eventId);
		return orders.place(customerId, eventId, List.copyOf(seatIds), admitted);
	}
}
