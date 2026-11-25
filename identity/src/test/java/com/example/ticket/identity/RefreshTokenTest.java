package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

/** Integration tests for refresh token rotation, reuse detection (family revocation) and logout (#32). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RefreshTokenTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Test
	void refreshRotatesTokenAndReusingOldTokenRevokesTheEntireFamily() throws Exception {
		String email = uniqueEmail();
		MvcTestResult registered = register(email);
		String rt1 = field(registered, "$.refreshToken");

		MvcTestResult r2 = refresh(rt1);
		assertThat(r2).hasStatus(200);
		String rt2 = field(r2, "$.refreshToken");
		assertThat(rt2).isNotEqualTo(rt1);

		MvcTestResult r3 = refresh(rt2);
		assertThat(r3).hasStatus(200);
		String rt3 = field(r3, "$.refreshToken");
		String at3 = field(r3, "$.accessToken");
		assertThat(rt3).isNotEqualTo(rt2);

		// Reusing an ancestor token revokes the whole family (including the newest token rt3 and /me)
		assertThat(refresh(rt1)).hasStatus(401);
		assertThat(refresh(rt3)).hasStatus(401);
		assertThat(me(at3)).hasStatus(401);
	}

	@Test
	void concurrentReuseOfOneRefreshTokenRevokesTheFamilyWithoutServerErrors() throws Exception {
		MvcTestResult registered = register(uniqueEmail());
		String rt1 = field(registered, "$.refreshToken");

		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch go = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>();
		String nextToken = null;
		try (var pool = Executors.newFixedThreadPool(2)) {
			Callable<MvcTestResult> call = () -> {
				ready.countDown();
				go.await();
				return refresh(rt1);
			};
			Future<MvcTestResult> f1 = pool.submit(call);
			Future<MvcTestResult> f2 = pool.submit(call);
			ready.await();
			go.countDown();
			for (MvcTestResult res : List.of(f1.get(), f2.get())) {
				statuses.add(res.getResponse().getStatus());
				if (res.getResponse().getStatus() == 200) {
					nextToken = field(res, "$.refreshToken");
				}
			}
		}

		assertThat(statuses).containsExactlyInAnyOrder(200, 401);
		assertThat(nextToken).isNotNull();
		// The losing concurrent reuse revoked the family, so the winner's new refresh token is rejected too
		assertThat(refresh(nextToken)).hasStatus(401);
	}

	@Test
	void expiredUnknownAndBlankRefreshTokensAreRejected() throws Exception {
		String email = uniqueEmail();
		MvcTestResult registered = register(email);
		String rt1 = field(registered, "$.refreshToken");
		long customerId = ((Number) JsonPath.read(registered.getResponse().getContentAsString(), "$.user.id")).longValue();

		jdbc.sql("""
				UPDATE refresh_tokens t
				SET expires_at = now() - interval '1 second'
				FROM refresh_families f
				WHERE f.id = t.family_id AND f.customer_id = :customerId""")
			.param("customerId", customerId)
			.update();

		assertThat(refresh(rt1)).hasStatus(401);
		assertThat(refresh("not-a-real-refresh-token")).hasStatus(401);
		assertThat(refresh("")).hasStatus(400);
	}

	@Test
	void refreshReflectsUpdatedCustomerRoleFromDatabase() throws Exception {
		String email = uniqueEmail();
		MvcTestResult registered = register(email);
		String rt1 = field(registered, "$.refreshToken");

		jdbc.sql("UPDATE customers SET role = 'ADMIN' WHERE email = :email").param("email", email).update();

		MvcTestResult refreshed = refresh(rt1);
		assertThat(refreshed).hasStatus(200);
		assertThat(refreshed).bodyJson().extractingPath("$.user.role").isEqualTo("ADMIN");
		assertThat(verifyJwt(field(refreshed, "$.accessToken")).getClaimAsString("role")).isEqualTo("ADMIN");
	}

	@Test
	void logoutRevokesSessionByRefreshTokenOrByBearerTokenAlone() throws Exception {
		String email = uniqueEmail();
		MvcTestResult s1 = register(email);
		String at1 = field(s1, "$.accessToken");
		String rt1 = field(s1, "$.refreshToken");

		MvcTestResult s2 = login(email, "198.51.100.20");
		String at2 = field(s2, "$.accessToken");
		String rt2 = field(s2, "$.refreshToken");

		// Logout session 1 using refreshToken body only
		MvcTestResult out1 = mvc.post().uri("/api/v1/auth/logout")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"refreshToken\":\"%s\"}".formatted(rt1))
			.exchange();
		assertThat(out1).hasStatus(200);
		assertThat(out1).bodyJson().extractingPath("$.message").isEqualTo("Logged out successfully");
		assertThat(refresh(rt1)).hasStatus(401);
		assertThat(me(at1)).hasStatus(401);

		// Session 2 is in a separate family and remains active
		assertThat(me(at2)).hasStatus(200);

		// Logout session 2 using Authorization header alone (no body, no Content-Type)
		MvcTestResult out2 = mvc.post().uri("/api/v1/auth/logout")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + at2)
			.exchange();
		assertThat(out2).hasStatus(200);
		assertThat(refresh(rt2)).hasStatus(401);
		assertThat(me(at2)).hasStatus(401);

		// Idempotent repeat logout still answers 200
		assertThat(mvc.post().uri("/api/v1/auth/logout").exchange()).hasStatus(200);
	}

	private MvcTestResult register(String email) {
		return mvc.post().uri("/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"secret1\",\"fullName\":\"Refresh Tester\"}".formatted(email))
			.exchange();
	}

	private MvcTestResult login(String email, String ip) {
		return mvc.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"secret1\"}".formatted(email))
			.with(req -> {
				req.setRemoteAddr(ip);
				return req;
			})
			.exchange();
	}

	private MvcTestResult refresh(String refreshToken) {
		return mvc.post().uri("/api/v1/auth/refresh")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"refreshToken\":\"%s\"}".formatted(refreshToken))
			.exchange();
	}

	private MvcTestResult me(String accessToken) {
		return mvc.get().uri("/api/v1/auth/me")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.exchange();
	}

	private Jwt verifyJwt(String token) throws Exception {
		String jwks = mvc.get().uri("/.well-known/jwks.json").exchange().getResponse().getContentAsString();
		RSAKey key = JWKSet.parse(jwks).getKeys().getFirst().toRSAKey();
		return NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build().decode(token);
	}

	private static String field(MvcTestResult result, String path) throws Exception {
		return JsonPath.read(result.getResponse().getContentAsString(), path).toString();
	}

	private static String uniqueEmail() {
		return "rt-" + UUID.randomUUID() + "@example.com";
	}
}
