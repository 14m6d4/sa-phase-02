package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Verifies the Redis sliding window clears after its TTL so logins recover cleanly. */
@SpringBootTest(properties = {
		"identity.login-rate-limit.max-failures=2",
		"identity.login-rate-limit.window=300ms"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LoginRateLimitWindowTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void rateLimitClearsAfterTheWindowExpires() {
		String email = "win-" + UUID.randomUUID() + "@example.com";
		assertThat(mvc.post().uri("/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"secret1\",\"fullName\":\"Window Tester\"}".formatted(email))
			.exchange()).hasStatus(201);

		assertThat(login(email, "wrong", "203.0.113.200")).hasStatus(401);
		assertThat(login(email, "wrong", "203.0.113.200")).hasStatus(401);
		assertThat(login(email, "secret1", "203.0.113.200")).hasStatus(429);

		await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(50))
			.untilAsserted(() -> assertThat(login(email, "secret1", "203.0.113.200")).hasStatus(200));
	}

	private MvcTestResult login(String email, String password, String ip) {
		return mvc.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password))
			.with(req -> {
				req.setRemoteAddr(ip);
				return req;
			})
			.exchange();
	}
}
