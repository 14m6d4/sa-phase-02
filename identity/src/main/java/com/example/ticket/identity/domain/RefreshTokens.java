package com.example.ticket.identity.domain;

import java.util.UUID;

/** Persistence port for refresh token families with rotation and reuse detection. */
public interface RefreshTokens {

	/** Starts a new refresh token family for the Customer and returns the initial opaque token. */
	IssuedRefreshToken issue(long customerId);

	/**
	 * Atomically rotates an active refresh token. Reusing an already-rotated token revokes the entire family
	 * before returning {@link RotationResult.Reused}.
	 */
	RotationResult rotate(String rawToken);

	/** Revokes the family that owns the given refresh token, if it exists. */
	void revokeByToken(String rawToken);

	/** Revokes the given refresh token family, if it exists. */
	void revokeFamily(UUID familyId);

	sealed interface RotationResult {

		record Rotated(Customer customer, UUID familyId, String refreshToken) implements RotationResult {
		}

		record Reused() implements RotationResult {
		}

		record Invalid() implements RotationResult {
		}
	}
}
