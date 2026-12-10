package com.example.ticket.sales.adapter.admission;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.ticket.sales.domain.Admissions;
import com.example.ticket.security.AdmissionToken;
import com.example.ticket.security.Jwks;

/**
 * Verifies Admission tokens locally (#38) against the Waiting Room's JWKS, through {@link AdmissionToken}. Deliberately
 * not a {@code JwtDecoder} bean, which would compete with the access token decoder.
 */
@Component
class JwtAdmissions implements Admissions {

	private final AdmissionToken.Verifier verifier;

	JwtAdmissions(@Value("${sales.admission.jwk-set-uri}") String jwkSetUri,
			@Value("${sales.admission.issuer}") String issuer) {
		verifier = AdmissionToken.verifier(Jwks.bounded(jwkSetUri), issuer);
	}

	@Override
	public boolean admits(String token, long customerId, long eventId) {
		return verifier.admits(token, customerId, eventId);
	}
}
