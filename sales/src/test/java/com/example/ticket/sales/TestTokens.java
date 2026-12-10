package com.example.ticket.sales;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.ticket.security.AdmissionToken;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Stands in for identity and the Waiting Room: signs access tokens and Admission tokens and serves their JWKS,
 * counting fetches of identity's. Every token but {@link #admission} is an access token signed as identity.
 */
final class TestTokens {

	/** identity's issuer, as sales expects it by default (application.properties). */
	static final String accessIssuer = "http://identity:8080";
	static final AtomicInteger accessJwksFetches = new AtomicInteger();
	static final String accessJwksUri;
	/** The Waiting Room's issuer, as sales expects it by default (application.properties). */
	static final String admissionIssuer = "http://waiting-room:8080";
	static final String admissionJwksUri;
	private static final RSAKey key = newKey();
	private static final RSAKey admissionKey = newKey("admission-key");

	static {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/.well-known/jwks.json", exchange -> {
				accessJwksFetches.incrementAndGet();
				serve(exchange, key);
			});
			server.createContext("/admission/jwks.json", exchange -> serve(exchange, admissionKey));
			server.start();
			String base = "http://localhost:" + server.getAddress().getPort();
			accessJwksUri = base + "/.well-known/jwks.json";
			admissionJwksUri = base + "/admission/jwks.json";
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void serve(HttpExchange exchange, RSAKey published) throws IOException {
		byte[] body = new JWKSet(published).toString().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(200, body.length);
		exchange.getResponseBody().write(body);
		exchange.close();
	}

	/** An Admission token as the Waiting Room signs it, valid for 2 minutes. */
	static String admission(long customer, long event) {
		Instant now = Instant.now();
		return AdmissionToken.sign(admissionKey, admissionIssuer, customer, event, now, now.plus(Duration.ofMinutes(2)));
	}

	/** A Customer's access token, as identity signs it, valid for 5 minutes. */
	static String access(long customer) {
		return sign(key, customer, Instant.now().plus(Duration.ofMinutes(5)));
	}

	/** An access token of an Admin, as identity signs it for a customers row with role ADMIN. */
	static String admin(long customer) {
		return sign(key, accessIssuer, customer, Instant.now().plus(Duration.ofMinutes(5)), "ADMIN");
	}

	/** Signed with identity's key, but claiming another issuer. */
	static String otherIssuer(long customer) {
		return sign(key, "http://elsewhere:8080", customer, Instant.now().plus(Duration.ofMinutes(5)));
	}

	static String expired(long customer) {
		return sign(key, customer, Instant.now().minus(Duration.ofMinutes(5)));
	}

	/** Same key id as identity's key, signed with another key. */
	static String forged(long customer) {
		RSAKey other = newKey(key.getKeyID());
		return sign(other, customer, Instant.now().plus(Duration.ofMinutes(5)));
	}

	/** Signed with a key whose id identity never published. */
	static String unknownKey(long customer) {
		return sign(newKey("unknown-" + java.util.UUID.randomUUID()), customer, Instant.now().plus(Duration.ofMinutes(5)));
	}

	/** Signed with identity's key, but missing the {@code tokenType} claim (S7). */
	static String withoutTokenType(long customer) {
		return sign(key, accessIssuer, customer, Instant.now().plus(Duration.ofMinutes(5)), "CUSTOMER", null);
	}

	/** Signed with identity's key, but carrying a non-access {@code tokenType} claim (S7). */
	static String withTokenType(long customer, Object tokenType) {
		return sign(key, accessIssuer, customer, Instant.now().plus(Duration.ofMinutes(5)), "CUSTOMER", tokenType);
	}

	private static String sign(RSAKey signer, long customer, Instant expiresAt) {
		return sign(signer, accessIssuer, customer, expiresAt);
	}

	private static String sign(RSAKey signer, String iss, long customer, Instant expiresAt) {
		return sign(signer, iss, customer, expiresAt, "CUSTOMER");
	}

	private static String sign(RSAKey signer, String iss, long customer, Instant expiresAt, String role) {
		return sign(signer, iss, customer, expiresAt, role, "ACCESS");
	}

	private static String sign(RSAKey signer, String iss, long customer, Instant expiresAt, String role,
			Object tokenType) {
		try {
			var claims = new JWTClaimsSet.Builder().issuer(iss).subject(Long.toString(customer)).claim("role", role)
				.issueTime(Date.from(expiresAt.minus(Duration.ofMinutes(5))))
				.expirationTime(Date.from(expiresAt));
			if (tokenType != null) {
				claims.claim("tokenType", tokenType);
			}
			var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build(),
					claims.build());
			jwt.sign(new RSASSASigner(signer));
			return jwt.serialize();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private static RSAKey newKey() {
		return newKey("test-key");
	}

	private static RSAKey newKey(String kid) {
		try {
			return new RSAKeyGenerator(2048).keyID(kid).generate();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private TestTokens() {
	}
}
