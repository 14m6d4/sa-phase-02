package com.example.ticket.identity.domain;

import java.util.Locale;

/** Identifies the account and client IP subject to failed-login rate limiting. */
public record LoginTarget(String account, String clientIp) {

	public LoginTarget {
		account = account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
		clientIp = (clientIp == null || clientIp.isBlank()) ? null : clientIp.trim();
	}
}
