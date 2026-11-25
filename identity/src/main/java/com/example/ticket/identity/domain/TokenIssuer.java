package com.example.ticket.identity.domain;

import java.util.UUID;

public interface TokenIssuer {

	/** A signed access token whose subject is the Customer id and whose {@code sid} names the refresh family. */
	String accessToken(Customer customer, UUID familyId);
}
