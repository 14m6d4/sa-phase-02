package com.example.ticket.identity.domain;

import java.util.Optional;

public interface TokenVerifier {

	/** Verifies an access token issued by identity; empty when malformed, forged, expired or wrong type. */
	Optional<AuthenticatedSession> verify(String accessToken);

	/**
	 * Verifies an access token's signature, issuer and type without rejecting on expiration. Used only for
	 * session revocation on logout so a recently expired access token can still revoke its refresh family.
	 */
	Optional<AuthenticatedSession> verifyIgnoringExpiry(String accessToken);
}
