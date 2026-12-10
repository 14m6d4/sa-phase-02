package com.example.ticket.security;

import java.time.Instant;
import java.util.Date;
import java.util.Set;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimNames;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

/**
 * The Admission token (#38, #108): the Waiting Room signs it, sales verifies it, and only this class knows its claims.
 * It is RS256 from the Waiting Room's issuer, {@code tokenType: ADMISSION}, with the Customer id as subject and the
 * Event as {@code eventId}, expiring with the Admission. Expiry allows 60 s of clock skew, as Spring's
 * {@code JwtTimestampValidator} did before: a 2-minute Admission is accepted for up to 3 minutes.
 */
public final class AdmissionToken {

	static final String TOKEN_TYPE = "tokenType";
	static final String ADMISSION = "ADMISSION";
	static final String EVENT_ID = "eventId";

	/** A token admitting this Customer to this Event until {@code expiresAt}, signed with the private {@code key}. */
	public static String sign(RSAKey key, String issuer, long customerId, long eventId, Instant issuedAt,
			Instant expiresAt) {
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
				new JWTClaimsSet.Builder()
					.issuer(issuer)
					.subject(Long.toString(customerId))
					.claim(EVENT_ID, eventId)
					.claim(TOKEN_TYPE, ADMISSION)
					.issueTime(Date.from(issuedAt))
					.expirationTime(Date.from(expiresAt))
					.build());
		try {
			jwt.sign(new RSASSASigner(key));
		}
		catch (JOSEException e) {
			throw new IllegalStateException("cannot sign with key " + key.getKeyID(), e);
		}
		return jwt.serialize();
	}

	/** Checks tokens against the public keys in {@code keys}, e.g. {@link Jwks#bounded}, and the issuer's name. */
	public static Verifier verifier(JWKSource<SecurityContext> keys, String issuer) {
		return new Verifier(keys, issuer);
	}

	public static final class Verifier {

		private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();

		private Verifier(JWKSource<SecurityContext> keys, String issuer) {
			processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
			processor.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(
					new JWTClaimsSet.Builder().issuer(issuer).claim(TOKEN_TYPE, ADMISSION).build(),
					Set.of(JWTClaimNames.SUBJECT, JWTClaimNames.EXPIRATION_TIME, EVENT_ID)));
		}

		/**
		 * Whether {@code token} is a valid, unexpired Admission of this Customer to this Event. Never throws: a token
		 * that cannot be checked (malformed, forged, or the keys unreachable) admits nobody.
		 */
		public boolean admits(String token, long customerId, long eventId) {
			JWTClaimsSet claims;
			try {
				claims = processor.process(token, null);
			}
			catch (Exception e) {
				return false;
			}
			return Long.toString(customerId).equals(claims.getSubject())
					&& claims.getClaim(EVENT_ID) instanceof Number event && event.longValue() == eventId;
		}
	}

	private AdmissionToken() {
	}
}
