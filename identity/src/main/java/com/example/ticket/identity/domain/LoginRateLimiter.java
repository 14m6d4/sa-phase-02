package com.example.ticket.identity.domain;

/** Ephemeral failed-login rate limiter keyed by account and client IP. */
public interface LoginRateLimiter {

	/** Throws {@link TooManyLoginAttemptsException} when either the account or client IP is currently limited. */
	void checkAllowed(String normalizedEmail, String clientIp);

	/**
	 * Records one failed login for both the account and client IP. Throws {@link TooManyLoginAttemptsException}
	 * when the failure itself exceeds the window limit (e.g. concurrent attempts racing past {@link #checkAllowed}).
	 */
	void recordFailure(String normalizedEmail, String clientIp);
}
