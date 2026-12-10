package com.example.ticket.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

import org.junit.jupiter.api.Test;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** The Admission token contract: the real signer against the real verifier, over the Waiting Room's public key. */
class AdmissionTokenTest {

	private static final String ISSUER = "http://waiting-room:8080";
	private static final RSAKey KEY = newKey("waiting-room-key");

	private final AdmissionToken.Verifier verifier = AdmissionToken
		.verifier(new ImmutableJWKSet<>(new JWKSet(KEY.toPublicJWK())), ISSUER);
	private final Instant now = Instant.now();

	@Test
	void admitsItsCustomerToItsEvent() {
		assertThat(verifier.admits(valid(7, 42), 7, 42)).isTrue();
	}

	@Test
	void admitsNoOtherCustomer() {
		assertThat(verifier.admits(valid(7, 42), 8, 42)).isFalse();
	}

	@Test
	void admitsToNoOtherEvent() {
		assertThat(verifier.admits(valid(7, 42), 7, 43)).isFalse();
	}

	@Test
	void expiredAdmitsNobodyPastTheClockSkew() {
		assertThat(verifier.admits(expiringAt(now.minusSeconds(30)), 7, 42)).as("within the 60 s skew").isTrue();
		assertThat(verifier.admits(expiringAt(now.minusSeconds(120)), 7, 42)).isFalse();
	}

	@Test
	void forgedWithTheSameKeyIdAdmitsNobody() {
		String forged = AdmissionToken.sign(newKey(KEY.getKeyID()), ISSUER, 7, 42, now, now.plusSeconds(120));
		assertThat(verifier.admits(forged, 7, 42)).isFalse();
	}

	@Test
	void otherIssuerAdmitsNobody() {
		String other = AdmissionToken.sign(KEY, "http://elsewhere:8080", 7, 42, now, now.plusSeconds(120));
		assertThat(verifier.admits(other, 7, 42)).isFalse();
	}

	@Test
	void otherTokenTypeAdmitsNobody() throws Exception {
		var claims = new JWTClaimsSet.Builder(SignedJWT.parse(valid(7, 42)).getJWTClaimsSet())
			.claim(AdmissionToken.TOKEN_TYPE, "ACCESS").build();
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
		jwt.sign(new RSASSASigner(KEY));
		assertThat(verifier.admits(jwt.serialize(), 7, 42)).isFalse();
	}

	@Test
	void malformedAdmitsNobodyWithoutThrowing() {
		assertThat(verifier.admits("not-a-token", 7, 42)).isFalse();
		assertThat(verifier.admits("", 7, 42)).isFalse();
	}

	@Test
	void signedTokenCarriesItsLifetime() throws Exception {
		Instant until = now.plus(Duration.ofMinutes(2));
		var claims = SignedJWT.parse(AdmissionToken.sign(KEY, ISSUER, 7, 42, now, until)).getJWTClaimsSet();
		assertThat(claims.getExpirationTime()).isEqualTo(Date.from(until.truncatedTo(ChronoUnit.SECONDS)));
		assertThat(claims.getIssueTime()).isEqualTo(Date.from(now.truncatedTo(ChronoUnit.SECONDS)));
	}

	private String valid(long customer, long event) {
		return AdmissionToken.sign(KEY, ISSUER, customer, event, now, now.plusSeconds(120));
	}

	private String expiringAt(Instant expiresAt) {
		return AdmissionToken.sign(KEY, ISSUER, 7, 42, expiresAt.minusSeconds(120), expiresAt);
	}

	private static RSAKey newKey(String kid) {
		try {
			return new RSAKeyGenerator(2048).keyID(kid).generate();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}
}
