package com.example.ticket.identity.domain;

public class TooManyLoginAttemptsException extends RuntimeException {

	private final long retryAfterSeconds;

	public TooManyLoginAttemptsException(long retryAfterSeconds) {
		super("too many failed login attempts");
		this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
	}

	public long retryAfterSeconds() {
		return retryAfterSeconds;
	}
}
