package com.example.ticket.security;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.List;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;

/** Remote JWK sets for verifying tokens locally. */
public final class Jwks {

	/**
	 * The JWKS at {@code uri}, fetched once and cached. A token with an unknown key id refetches it, at most twice per
	 * 30 s (Nimbus' rate limit, failed fetches included); once that budget is spent the source holds no key, so the
	 * token is rejected as unsigned rather than failing, and forged key ids cannot make every request call the issuer.
	 * The cost: after the issuer restarts with a new key, its tokens are rejected only while the budget is spent (e.g.
	 * by forged key ids), until the 30 s window ends; a steady stream of forged key ids extends that.
	 */
	public static JWKSource<SecurityContext> bounded(String uri) {
		JWKSource<SecurityContext> remote;
		try {
			remote = JWKSourceBuilder.create(URI.create(uri).toURL()).build();
		}
		catch (MalformedURLException e) {
			throw new IllegalArgumentException("not a JWKS URL: " + uri, e);
		}
		return (selector, context) -> {
			try {
				return remote.get(selector, context);
			}
			catch (RateLimitReachedException e) {
				return List.of(); // no matching key: rejected, not an error
			}
		};
	}

	private Jwks() {
	}
}
