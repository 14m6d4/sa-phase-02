package com.example.ticket.sales.domain;

import java.util.List;

/** Port to the database, which decides Seat ownership (it is the arbiter, not this code). */
public interface Orders {

	/**
	 * Creates a Pending Order claiming all the Seats, or none of them.
	 *
	 * @throws PendingOrderExistsException when the Customer already has a Pending Order for the Event
	 * @throws OrderRejectedException when the Event is not On Sale, the Seat Cap is exceeded or a Seat is already
	 *         claimed
	 */
	Order place(long customerId, long eventId, List<Long> seatIds);
}
