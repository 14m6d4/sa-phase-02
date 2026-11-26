package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Integration tests for refresh token rotation, reuse detection (family revocation), family TTL cap and logout (#32). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RefreshTokenTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	private AuthTestClient client;

	@BeforeEach
	void setUp() {
		client = new AuthTestClient(mvc);
	}

	@Test
	void refreshRotatesTokenAndReusingOldTokenRevokesTheEntireFamily() throws Exception {
		String email = AuthTestClient.uniqueEmail("rt");
		MvcTestResult registered = client.register(email, "secret-pass-1");
		String rt1 = AuthTestClient.stringField(registered, "$.refreshToken");

		MvcTestResult r2 = client.refresh(rt1);
		assertThat(r2).hasStatus(200);
		String rt2 = AuthTestClient.stringField(r2, "$.refreshToken");
		assertThat(rt2).isNotEqualTo(rt1);

		MvcTestResult r3 = client.refresh(rt2);
		assertThat(r3).hasStatus(200);
		String rt3 = AuthTestClient.stringField(r3, "$.refreshToken");
		String at3 = AuthTestClient.stringField(r3, "$.accessToken");
		assertThat(rt3).isNotEqualTo(rt2);

		// Reusing an ancestor token revokes the whole family (including the newest token rt3 and /me)
		assertThat(client.refresh(rt1)).hasStatus(401);
		assertThat(client.refresh(rt3)).hasStatus(401);
		assertThat(client.me(at3)).hasStatus(401);
	}

	@Test
	void concurrentReuseOfOneRefreshTokenRevokesTheFamilyWithoutServerErrors() throws Exception {
		MvcTestResult registered = client.register(AuthTestClient.uniqueEmail("rt"), "secret-pass-1");
		String rt1 = AuthTestClient.stringField(registered, "$.refreshToken");

		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch go = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>();
		String nextToken = null;
		try (var pool = Executors.newFixedThreadPool(2)) {
			Callable<MvcTestResult> call = () -> {
				ready.countDown();
				go.await();
				return client.refresh(rt1);
			};
			Future<MvcTestResult> f1 = pool.submit(call);
			Future<MvcTestResult> f2 = pool.submit(call);
			ready.await();
			go.countDown();
			for (MvcTestResult res : List.of(f1.get(), f2.get())) {
				statuses.add(res.getResponse().getStatus());
				if (res.getResponse().getStatus() == 200) {
					nextToken = AuthTestClient.stringField(res, "$.refreshToken");
				}
			}
		}

		assertThat(statuses).containsExactlyInAnyOrder(200, 401);
		assertThat(nextToken).isNotNull();
		// The losing concurrent reuse revoked the family, so the winner's new refresh token is rejected too
		assertThat(client.refresh(nextToken)).hasStatus(401);
	}

	@Test
	void expiredTokenAndExpiredFamilyAreRejected() throws Exception {
		String email = AuthTestClient.uniqueEmail("rt");
		MvcTestResult registered = client.register(email, "secret-pass-1");
		String rt1 = AuthTestClient.stringField(registered, "$.refreshToken");
		long customerId = AuthTestClient.longField(registered, "$.user.id");

		jdbc.sql("""
				UPDATE refresh_tokens t
				SET expires_at = now() - interval '1 second'
				FROM refresh_families f
				WHERE f.id = t.family_id AND f.customer_id = :customerId""")
			.param("customerId", customerId)
			.update();

		assertThat(client.refresh(rt1)).hasStatus(401);
		assertThat(client.refresh("not-a-real-refresh-token")).hasStatus(401);
		assertThat(client.refresh("")).hasStatus(400);

		// A refresh family past its absolute max TTL cannot be rotated or used for /me even with an unexpired token
		MvcTestResult fresh = client.login(email, "secret-pass-1", "198.51.100.19");
		String freshRt = AuthTestClient.stringField(fresh, "$.refreshToken");
		String freshAt = AuthTestClient.stringField(fresh, "$.accessToken");
		jdbc.sql("UPDATE refresh_families SET expires_at = now() - interval '1 second' WHERE customer_id = :customerId")
			.param("customerId", customerId)
			.update();
		assertThat(client.refresh(freshRt)).hasStatus(401);
		assertThat(client.me(freshAt)).hasStatus(401);
	}

	@Test
	void refreshReflectsUpdatedCustomerRoleFromDatabase() throws Exception {
		String email = AuthTestClient.uniqueEmail("rt");
		MvcTestResult registered = client.register(email, "secret-pass-1");
		String rt1 = AuthTestClient.stringField(registered, "$.refreshToken");

		jdbc.sql("UPDATE customers SET role = 'ADMIN' WHERE email = :email").param("email", email).update();

		MvcTestResult refreshed = client.refresh(rt1);
		assertThat(refreshed).hasStatus(200);
		assertThat(refreshed).bodyJson().extractingPath("$.user.role").isEqualTo("ADMIN");
		assertThat(client.verifyJwt(AuthTestClient.stringField(refreshed, "$.accessToken")).getClaimAsString("role"))
			.isEqualTo("ADMIN");
	}

	@Test
	void logoutRevokesSessionByRefreshTokenOrByBearerTokenAlone() throws Exception {
		String email = AuthTestClient.uniqueEmail("rt");
		MvcTestResult s1 = client.register(email, "secret-pass-1");
		String at1 = AuthTestClient.stringField(s1, "$.accessToken");
		String rt1 = AuthTestClient.stringField(s1, "$.refreshToken");

		MvcTestResult s2 = client.login(email, "secret-pass-1", "198.51.100.20");
		String at2 = AuthTestClient.stringField(s2, "$.accessToken");
		String rt2 = AuthTestClient.stringField(s2, "$.refreshToken");

		// Logout session 1 using refreshToken body only
		MvcTestResult out1 = mvc.post().uri("/api/v1/auth/logout")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"refreshToken\":\"%s\"}".formatted(rt1))
			.exchange();
		assertThat(out1).hasStatus(200);
		assertThat(out1).bodyJson().extractingPath("$.message").isEqualTo("Logged out successfully");
		assertThat(client.refresh(rt1)).hasStatus(401);
		assertThat(client.me(at1)).hasStatus(401);

		// Session 2 is in a separate family and remains active
		assertThat(client.me(at2)).hasStatus(200);

		// Logout session 2 using Authorization header alone (no body, no Content-Type)
		MvcTestResult out2 = mvc.post().uri("/api/v1/auth/logout")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + at2)
			.exchange();
		assertThat(out2).hasStatus(200);
		assertThat(client.refresh(rt2)).hasStatus(401);
		assertThat(client.me(at2)).hasStatus(401);

		// Idempotent repeat logout still answers 200
		assertThat(mvc.post().uri("/api/v1/auth/logout").exchange()).hasStatus(200);
	}
}
