package com.example.ticket.waitingroom;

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

/** Stands in for identity: signs Customer access tokens and serves their JWKS. */
final class TestTokens {

	static final String jwksUri;
	private static final RSAKey key;

	static {
		try {
			key = new RSAKeyGenerator(2048).keyID("identity-test-key").generate();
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
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	/** An access token as identity signs it (application.properties names its issuer). */
	static String customer(long id) {
		try {
			var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
					new JWTClaimsSet.Builder().issuer("http://identity:8080").subject(Long.toString(id))
						.claim("role", "CUSTOMER").claim("tokenType", "ACCESS")
						.issueTime(new Date())
						.expirationTime(Date.from(Instant.now().plus(Duration.ofMinutes(5))))
						.build());
			jwt.sign(new RSASSASigner(key));
			return "Bearer " + jwt.serialize();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private TestTokens() {
	}
}
