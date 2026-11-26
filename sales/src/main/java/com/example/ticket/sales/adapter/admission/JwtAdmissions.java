package com.example.ticket.sales.adapter.admission;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

import com.example.ticket.sales.domain.Admissions;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;

/**
 * Verifies admission tokens locally against the Waiting Room's JWKS (#18), fetched once and cached like identity's in
 * common-security: an unknown key id refetches at most twice per 30 s, and a token that cannot be checked admits
 * nobody. A valid token is RS256 from the Waiting Room's issuer, {@code tokenType: ADMISSION}, unexpired, with the
 * Customer as subject and the Event as {@code eventId}. Deliberately not a {@code JwtDecoder} bean, which would
 * compete with the access token decoder.
 */
@Component
class JwtAdmissions implements Admissions {

	private final NimbusJwtDecoder decoder;

	JwtAdmissions(@Value("${sales.admission.jwk-set-uri}") String jwkSetUri,
			@Value("${sales.admission.issuer}") String issuer) throws MalformedURLException {
		JWKSource<SecurityContext> remote = JWKSourceBuilder.create(URI.create(jwkSetUri).toURL()).build();
		JWKSource<SecurityContext> keys = (selector, context) -> {
			try {
				return remote.get(selector, context);
			}
			catch (RateLimitReachedException e) {
				return List.of();
			}
		};
		decoder = NimbusJwtDecoder.withJwkSource(keys).build();
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
				new JwtClaimValidator<Object>("tokenType", "ADMISSION"::equals)));
	}

	@Override
	public boolean admits(String token, long customerId, long eventId) {
		Jwt jwt;
		try {
			jwt = decoder.decode(token);
		}
		catch (JwtException e) {
			return false;
		}
		return jwt.getExpiresAt() != null && Long.toString(customerId).equals(jwt.getSubject())
				&& jwt.getClaim("eventId") instanceof Number event && event.longValue() == eventId;
	}
}
