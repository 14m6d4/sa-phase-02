package com.example.ticket.identity.domain;

public interface TokenIssuer {

	/** A signed access token whose subject is the Customer id. */
	String accessToken(Customer customer);
}
