package com.example.ticket.identity.domain;

import java.util.Locale;

/** Registers Customers, logs them in, rotates refresh tokens, logs out and resolves active sessions. */
public class Accounts {

	public static final int MAX_EMAIL_LENGTH = 254;
	public static final int MAX_FULL_NAME_LENGTH = 255;

	private final Customers customers;
	private final PasswordHasher passwords;
	private final TokenIssuer tokens;
	private final TokenVerifier verifier;
	private final RefreshTokens refreshTokens;
	private final LoginRateLimiter loginRateLimiter;
	private final Transactions transactions;
	// checked when the email is unknown, so a miss costs as much as a wrong password
	private final String unknownCustomerHash;

	public Accounts(Customers customers, PasswordHasher passwords, TokenIssuer tokens, TokenVerifier verifier,
			RefreshTokens refreshTokens, LoginRateLimiter loginRateLimiter, Transactions transactions) {
		this.customers = customers;
		this.passwords = passwords;
		this.tokens = tokens;
		this.verifier = verifier;
		this.refreshTokens = refreshTokens;
		this.loginRateLimiter = loginRateLimiter;
		this.transactions = transactions;
		this.unknownCustomerHash = passwords.hash("unknown customer");
	}

	public Session register(String email, String password, String fullName) {
		String normalizedEmail = normalizeEmail(email);
		String normalizedName = normalizeFullName(fullName);
		PasswordPolicy.validate(password);
		String passwordHash = passwords.hash(password);
		return transactions.execute(() -> {
			Customer customer = customers.add(normalizedEmail, passwordHash, normalizedName);
			return startSession(customer);
		});
	}

	public Session logIn(String email, String password, String clientIp) {
		LoginTarget target = new LoginTarget(email, clientIp);
		loginRateLimiter.checkAllowed(target);
		var customer = customers.byEmail(target.account());
		boolean matches = passwords.matches(password, customer.map(Customer::passwordHash).orElse(unknownCustomerHash));
		if (customer.isEmpty() || !matches) {
			loginRateLimiter.recordFailure(target);
			throw new LoginFailedException();
		}
		return startSession(customer.get());
	}

	public Session refresh(String refreshToken) {
		RefreshTokens.RotatedRefreshToken rotated = refreshTokens.rotate(refreshToken)
			.orElseThrow(InvalidRefreshTokenException::new);
		Customer customer = customers.byId(rotated.customerId())
			.orElseThrow(InvalidRefreshTokenException::new);
		return new Session(customer, tokens.accessToken(customer, rotated.familyId()), rotated.refreshToken());
	}

	public void logOut(String refreshToken, String accessToken) {
		if (refreshToken != null && !refreshToken.isBlank()) {
			refreshTokens.revokeByToken(refreshToken);
		}
		if (accessToken != null && !accessToken.isBlank()) {
			verifier.verifyIgnoringExpiry(accessToken)
				.ifPresent(session -> refreshTokens.revokeFamily(session.familyId()));
		}
	}

	public Customer currentCustomer(String accessToken) {
		if (accessToken == null || accessToken.isBlank()) {
			throw new UnauthenticatedException();
		}
		AuthenticatedSession session = verifier.verify(accessToken).orElseThrow(UnauthenticatedException::new);
		if (!refreshTokens.isFamilyActive(session.familyId())) {
			throw new UnauthenticatedException();
		}
		return customers.byId(session.customerId()).orElseThrow(UnauthenticatedException::new);
	}

	private Session startSession(Customer customer) {
		IssuedRefreshToken refresh = refreshTokens.issue(customer.id());
		return new Session(customer, tokens.accessToken(customer, refresh.familyId()), refresh.token());
	}

	private static String normalizeEmail(String email) {
		if (email == null || email.isBlank()) {
			throw new IllegalArgumentException("email must not be blank");
		}
		String normalized = email.trim().toLowerCase(Locale.ROOT);
		if (normalized.length() > MAX_EMAIL_LENGTH) {
			throw new IllegalArgumentException("email must be at most " + MAX_EMAIL_LENGTH + " characters");
		}
		return normalized;
	}

	private static String normalizeFullName(String fullName) {
		if (fullName == null || fullName.isBlank()) {
			throw new IllegalArgumentException("full name must not be blank");
		}
		String normalized = fullName.trim();
		if (normalized.length() > MAX_FULL_NAME_LENGTH) {
			throw new IllegalArgumentException("full name must be at most " + MAX_FULL_NAME_LENGTH + " characters");
		}
		return normalized;
	}
}
