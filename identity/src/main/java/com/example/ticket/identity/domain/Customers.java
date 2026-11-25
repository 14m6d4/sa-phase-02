package com.example.ticket.identity.domain;

import java.util.Optional;
import java.util.UUID;

public interface Customers {

	/** Stores a new Customer; throws {@link EmailTakenException} when the email is registered already. */
	Customer add(String email, String passwordHash, String fullName);

	Optional<Customer> byEmail(String email);

	/** Loads the Customer only when the refresh family is still active (not revoked). */
	Optional<Customer> byActiveSession(long customerId, UUID familyId);
}
