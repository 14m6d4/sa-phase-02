package com.example.ticket.waitingroom.domain;

import java.time.Instant;

/**
 * What the Customer learns about its place: while waiting, how many are ahead and when to ask again; once admitted,
 * the admission token and when it lapses.
 */
public record Standing(boolean admitted, long ahead, long retryAfterSeconds, String admissionToken,
		Instant admissionExpiresAt) {

	static Standing waiting(long ahead, long retryAfterSeconds) {
		return new Standing(false, ahead, retryAfterSeconds, null, null);
	}

	static Standing admitted(String token, Instant expiresAt) {
		return new Standing(true, 0, 0, token, expiresAt);
	}
}
