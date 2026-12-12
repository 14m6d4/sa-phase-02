package com.example.ticket.sales.domain;

import java.util.List;
import java.util.Optional;

/** Port to the database, which decides Seat ownership (it is the arbiter, not this code). */
public interface Orders {

	/**
	 * Creates a Pending Order claiming all the Seats, or none of them.
	 *
	 * @param admitted whether the Customer holds a verified Admission to the Event; a Gated Event requires one
	 * @throws PendingOrderExistsException when the Customer already has a Pending Order for the Event
	 * @throws AdmissionRequiredException when the Event is gated and {@code admitted} is false
	 * @throws OrderRejectedException when the Event is not On Sale, the Seat Cap is exceeded or a Seat is already
	 *         claimed
	 */
	Order place(long customerId, long eventId, List<Long> seatIds, boolean admitted);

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

	/** The Customer's Orders, newest first, each as of now like {@link #find}, optionally of one status as of now. */
	Page<Order> mine(long customerId, OrderStatus status, PageRequest page);

	/**
	 * Commits the Order's payment row unless it exists, while the Order is Pending within its Hold and its Event
	 * is On Sale and not started.
	 *
	 * @return true when the charge may go ahead (a payment row of this Pending Order is not voided), false when the
	 *         Order is already Paid
	 * @throws NotFoundException when the Customer has no such Order
	 * @throws OrderNotPendingException when the Order cannot be paid
	 */
	boolean startPayment(long customerId, long orderId);

	/**
	 * After the capture, in one transaction, every step conditional: the Order becomes Paid (Pending, within grace,
	 * Event On Sale), its Seats sold, its Tickets issued, its payment Captured.
	 *
	 * @return true when the Order is Paid, by this call or by a parallel one with the same charge; false when it
	 *         cannot become Paid and the charge must be voided
	 */
	boolean completePayment(long orderId);

	/** Records that the provider voided the Order's charge. */
	void paymentVoided(long orderId);

	/**
	 * Claims, for one pass of the orphan-charge voider, a batch of unvoided payments whose Order is not Paid and is
	 * past its Hold and grace, skipping those another pass holds or claimed; the claim lapses after a while, so
	 * a pass that dies leaves them to a later one.
	 *
	 * @return the Order ids whose charges to void
	 */
	List<Long> claimOrphanCharges();

	/**
	 * The Customer gives up their Pending Order within its Hold; its Seats are free again.
	 *
	 * @throws NotFoundException when the Customer has no such Order
	 * @throws PaymentStartedException when a payment row exists
	 * @throws OrderNotPendingException when the Order is not Pending or its Hold has lapsed
	 */
	void cancel(long customerId, long orderId);
}
