package com.example.ticket.identity;

import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

/** Shared MockMvc helpers for identity HTTP integration tests. */
final class AuthTestClient {

	private final MockMvcTester mvc;

	AuthTestClient(MockMvcTester mvc) {
		this.mvc = mvc;
	}

	static String uniqueEmail(String prefix) {
		return prefix + "-" + UUID.randomUUID() + "@example.com";
	}

	MvcTestResult register(String email, String password) {
		return register(email, password, "Nguyen Van A");
	}

	MvcTestResult register(String email, String password, String fullName) {
		return mvc.post().uri("/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\",\"fullName\":\"%s\"}".formatted(email, password, fullName))
			.exchange();
	}

	MvcTestResult login(String email, String password, String ip) {
		return mvc.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password))
			.with(req -> {
				req.setRemoteAddr(ip);
				return req;
			})
			.exchange();
	}

	MvcTestResult refresh(String refreshToken) {
		return mvc.post().uri("/api/v1/auth/refresh")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"refreshToken\":\"%s\"}".formatted(refreshToken))
			.exchange();
	}

	MvcTestResult me(String accessToken) {
		return mvc.get().uri("/api/v1/auth/me")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.exchange();
	}

	Jwt verifyJwt(String accessToken) throws Exception {
		String jwks = mvc.get().uri("/.well-known/jwks.json").exchange().getResponse().getContentAsString();
		RSAKey key = JWKSet.parse(jwks).getKeys().getFirst().toRSAKey();
		if (key.isPrivate()) {
			throw new AssertionError("JWKS must publish public keys only");
		}
		return NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build().decode(accessToken);
	}

	static String stringField(MvcTestResult result, String path) throws Exception {
		return JsonPath.read(result.getResponse().getContentAsString(), path).toString();
	}

	static long longField(MvcTestResult result, String path) throws Exception {
		return ((Number) JsonPath.read(result.getResponse().getContentAsString(), path)).longValue();
	}
}
