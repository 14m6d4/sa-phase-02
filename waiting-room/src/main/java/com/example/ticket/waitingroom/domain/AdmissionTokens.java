package com.example.ticket.waitingroom.domain;

import java.time.Instant;

/** Port to the signer of admission tokens, which sales verifies on Order creation for a Gated Event. */
public interface AdmissionTokens {

	/** A token that proves the Admission of this Customer to this Event, valid until {@code expiresAt}. */
	String sign(long customerId, long eventId, Instant expiresAt);
}
