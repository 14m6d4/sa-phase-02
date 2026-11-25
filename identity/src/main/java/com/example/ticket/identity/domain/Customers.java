package com.example.ticket.identity.domain;

import java.util.Optional;

public interface Customers {

	/** Stores a new Customer; throws {@link EmailTakenException} when the email is registered already. */
	Customer add(String email, String passwordHash, String fullName);

	Optional<Customer> byEmail(String email);

	Optional<Customer> byId(long id);
}
