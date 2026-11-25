package com.example.ticket.identity.domain;

import java.util.Optional;

public interface TokenVerifier {

	/** Verifies an access token issued by identity; empty when malformed, forged, expired or wrong type. */
	Optional<AuthenticatedSession> verify(String accessToken);
}
