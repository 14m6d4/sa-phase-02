package com.example.ticket.identity.domain;

public class RateLimiterUnavailableException extends RuntimeException {

	public RateLimiterUnavailableException() {
		super("login rate limiter is unavailable");
	}
}
