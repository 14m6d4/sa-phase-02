package com.example.ticket.identity.domain;

import java.util.Locale;

/** Registers Customers, logs them in, rotates refresh tokens, logs out and resolves active sessions. */
public class Accounts {

	private final Customers customers;
	private final PasswordHasher passwords;
	private final TokenIssuer tokens;
	private final TokenVerifier verifier;
	private final RefreshTokens refreshTokens;
	private final LoginRateLimiter loginRateLimiter;
	// checked when the email is unknown, so a miss costs as much as a wrong password
	private final String unknownCustomerHash;

	public Accounts(Customers customers, PasswordHasher passwords, TokenIssuer tokens, TokenVerifier verifier,
			RefreshTokens refreshTokens, LoginRateLimiter loginRateLimiter) {
		this.customers = customers;
		this.passwords = passwords;
		this.tokens = tokens;
		this.verifier = verifier;
		this.refreshTokens = refreshTokens;
		this.loginRateLimiter = loginRateLimiter;
		this.unknownCustomerHash = passwords.hash("unknown customer");
	}

	public Session register(String email, String password, String fullName) {
		Customer customer = customers.add(normalize(email), passwords.hash(password), fullName);
		return startSession(customer);
	}

	public Session logIn(String email, String password, String clientIp) {
		String normalizedEmail = normalize(email);
		loginRateLimiter.checkAllowed(normalizedEmail, clientIp);
		var customer = customers.byEmail(normalizedEmail);
		boolean matches = passwords.matches(password, customer.map(Customer::passwordHash).orElse(unknownCustomerHash));
		if (customer.isEmpty() || !matches) {
			loginRateLimiter.recordFailure(normalizedEmail, clientIp);
			throw new LoginFailedException();
		}
		return startSession(customer.get());
	}

	public Session refresh(String refreshToken) {
		return switch (refreshTokens.rotate(refreshToken)) {
			case RefreshTokens.RotationResult.Rotated rotated -> new Session(rotated.customer(),
					tokens.accessToken(rotated.customer(), rotated.familyId()), rotated.refreshToken());
			case RefreshTokens.RotationResult.Reused ignored -> throw new InvalidRefreshTokenException();
			case RefreshTokens.RotationResult.Invalid ignored -> throw new InvalidRefreshTokenException();
		};
	}

	public void logOut(String refreshToken, String accessToken) {
		if (refreshToken != null && !refreshToken.isBlank()) {
			refreshTokens.revokeByToken(refreshToken);
		}
		if (accessToken != null && !accessToken.isBlank()) {
			verifier.verify(accessToken).ifPresent(session -> refreshTokens.revokeFamily(session.familyId()));
		}
	}

	public Customer currentCustomer(String accessToken) {
		if (accessToken == null || accessToken.isBlank()) {
			throw new UnauthenticatedException();
		}
		AuthenticatedSession session = verifier.verify(accessToken).orElseThrow(UnauthenticatedException::new);
		return customers.byActiveSession(session.customerId(), session.familyId())
			.orElseThrow(UnauthenticatedException::new);
	}

	private Session startSession(Customer customer) {
		IssuedRefreshToken refresh = refreshTokens.issue(customer.id());
		return new Session(customer, tokens.accessToken(customer, refresh.familyId()), refresh.token());
	}

	private static String normalize(String email) {
		return email.trim().toLowerCase(Locale.ROOT);
	}
}
