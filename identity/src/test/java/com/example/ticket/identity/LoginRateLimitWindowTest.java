package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** Verifies the Redis sliding window clears after its TTL so logins recover cleanly. */
@SpringBootTest(properties = {
		"identity.login-rate-limit.max-failures=2",
		"identity.login-rate-limit.window=1500ms"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LoginRateLimitWindowTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void rateLimitClearsAfterTheWindowExpires() {
		var client = new AuthTestClient(mvc);
		String email = AuthTestClient.uniqueEmail("win");
		assertThat(client.register(email, "secret-pass-1")).hasStatus(201);

		assertThat(client.login(email, "wrong", "203.0.113.200")).hasStatus(401);
		assertThat(client.login(email, "wrong", "203.0.113.200")).hasStatus(401);
		assertThat(client.login(email, "secret-pass-1", "203.0.113.200")).hasStatus(429);

		await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100))
			.untilAsserted(() -> assertThat(client.login(email, "secret-pass-1", "203.0.113.200")).hasStatus(200));
	}
}
