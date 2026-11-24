package com.example.ticket.identity.domain;

import java.util.Locale;

/** Registers Customers and logs them in, handing out an access token either way. */
public class Accounts {

	private final Customers customers;
	private final PasswordHasher passwords;
	private final TokenIssuer tokens;
	// checked when the email is unknown, so a miss costs as much as a wrong password
	private final String unknownCustomerHash;

	public Accounts(Customers customers, PasswordHasher passwords, TokenIssuer tokens) {
		this.customers = customers;
		this.passwords = passwords;
		this.tokens = tokens;
		this.unknownCustomerHash = passwords.hash("unknown customer");
	}

	public Session register(String email, String password, String fullName) {
		Customer customer = customers.add(normalize(email), passwords.hash(password), fullName);
		return new Session(customer, tokens.accessToken(customer));
	}

	public Session logIn(String email, String password) {
		var customer = customers.byEmail(normalize(email));
		boolean matches = passwords.matches(password, customer.map(Customer::passwordHash).orElse(unknownCustomerHash));
		if (customer.isEmpty() || !matches) {
			throw new LoginFailedException();
		}
		return new Session(customer.get(), tokens.accessToken(customer.get()));
	}

	private static String normalize(String email) {
		return email.trim().toLowerCase(Locale.ROOT);
	}
}
