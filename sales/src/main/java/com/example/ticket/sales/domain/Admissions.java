package com.example.ticket.sales.domain;

/** Port to the verifier of admission tokens, signed by the Waiting Room of a Gated Event. */
public interface Admissions {

	/**
	 * Whether {@code token} is a valid, unexpired Admission of this Customer to this Event. Never throws: a token that
	 * cannot be checked (malformed, forged, or the Waiting Room's keys unreachable) admits nobody.
	 */
	boolean admits(String token, long customerId, long eventId);
}
