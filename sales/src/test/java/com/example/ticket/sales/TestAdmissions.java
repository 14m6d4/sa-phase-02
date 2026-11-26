package com.example.ticket.sales;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/** Stands in for the Waiting Room: signs admission tokens and serves their JWKS. */
final class TestAdmissions {

	/** The Waiting Room's issuer, as sales expects it by default (application.properties). */
	static final String issuer = "http://waiting-room:8080";
	static final String jwksUri;
	private static final RSAKey key = newKey("admission-key");

	static {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/.well-known/jwks.json", exchange -> {
				byte[] body = new JWKSet(key).toPublicJWKSet().toString().getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().add("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
				exchange.close();
			});
			server.start();
			jwksUri = "http://localhost:" + server.getAddress().getPort() + "/.well-known/jwks.json";
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static String valid(long customer, long event) {
		return sign(key, issuer, customer, event, "ADMISSION", Instant.now().plus(Duration.ofMinutes(2)));
	}

	static String expired(long customer, long event) {
		return sign(key, issuer, customer, event, "ADMISSION", Instant.now().minus(Duration.ofMinutes(2)));
	}

	/** Same key id as the Waiting Room's key, signed with another key. */
	static String forged(long customer, long event) {
		return sign(newKey(key.getKeyID()), issuer, customer, event, "ADMISSION",
				Instant.now().plus(Duration.ofMinutes(2)));
	}

	static String otherIssuer(long customer, long event) {
		return sign(key, "http://elsewhere:8080", customer, event, "ADMISSION",
				Instant.now().plus(Duration.ofMinutes(2)));
	}

	static String withTokenType(long customer, long event, String tokenType) {
		return sign(key, issuer, customer, event, tokenType, Instant.now().plus(Duration.ofMinutes(2)));
	}

	private static String sign(RSAKey signer, String iss, long customer, long event, String tokenType,
			Instant expiresAt) {
		try {
			var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build(),
					new JWTClaimsSet.Builder().issuer(iss).subject(Long.toString(customer)).claim("eventId", event)
						.claim("tokenType", tokenType)
						.issueTime(Date.from(expiresAt.minus(Duration.ofMinutes(2))))
						.expirationTime(Date.from(expiresAt))
						.build());
			jwt.sign(new RSASSASigner(signer));
			return jwt.serialize();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private static RSAKey newKey(String kid) {
		try {
			return new RSAKeyGenerator(2048).keyID(kid).generate();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private TestAdmissions() {
	}
}
