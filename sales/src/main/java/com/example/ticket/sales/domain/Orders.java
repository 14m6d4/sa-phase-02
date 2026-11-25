package com.example.ticket.sales.domain;

import java.util.List;
import java.util.Optional;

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

	/**
	 * Cancels the Pending Orders of Cancelled Events, marks Pending Orders past their grace Expired, and frees
	 * their Seats. Lapsed Seats are already claimable by time; for them this only keeps the stored status fresh.
	 *
	 * @return how many Orders it ended
	 */
	int sweep();

	/**
	 * The Customer's Order, as of now: a Pending Order whose Hold has lapsed reads as Expired, though its stored
	 * status changes only after grace. Reads never write.
	 */
	Optional<Order> find(long customerId, long orderId);
}
