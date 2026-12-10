package com.example.ticket.waitingroom.domain;

import java.util.Optional;

/**
 * Port to the shared line of every Gated Event. Every operation is atomic across all waiting-room instances.
 *
 * @throws WaitingRoomUnavailableException from any method when the line's store cannot answer (fails closed)
 */
public interface Line {

	/**
	 * Gives the Customer a place unless it already has one, which is then returned unchanged (one place per Customer
	 * per Event). A place taken {@code beforeSale} is random and ahead of every place taken once Admission has started;
	 * later places are in order of arrival. A Customer whose Admission lapsed is out and gets a new place at the back.
	 * Every Customer that ever took a place from {@code address} counts against that address's limit for the Event.
	 *
	 * @throws AddressFullException when the Customer has never had a place and {@code address} has no place left
	 */
	Place join(long eventId, long customerId, boolean beforeSale, String address);

	/** The Customer's current place; empty when it never joined or its Admission lapsed. */
	Optional<Place> find(long eventId, long customerId);

	/**
	 * Admits the first Customers in line as far as the Event's fixed Admission rate allows since the last call (from any
	 * instance).
	 *
	 * @return how many Customers were admitted
	 */
	int admit(long eventId);
}
