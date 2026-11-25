package com.example.ticket.identity.domain;

import java.util.Optional;
import java.util.UUID;

/** Persistence port for refresh token families with rotation and reuse detection. */
public interface RefreshTokens {

	/** Starts a new refresh token family for the Customer and returns the initial opaque token. */
	IssuedRefreshToken issue(long customerId);

	/**
	 * Atomically rotates an active refresh token. Reusing an already-rotated token commits revocation of the
	 * entire family before returning empty; expired, revoked, or unknown tokens also return empty.
	 */
	Optional<RotatedRefreshToken> rotate(String rawToken);

	/** Returns whether the refresh family exists, has not been revoked, and has not exceeded its max lifetime. */
	boolean isFamilyActive(UUID familyId);

	/** Revokes the family that owns the given refresh token, if it exists. */
	void revokeByToken(String rawToken);

	/** Revokes the given refresh token family, if it exists. */
	void revokeFamily(UUID familyId);

	record RotatedRefreshToken(long customerId, UUID familyId, String refreshToken) {
	}
}
