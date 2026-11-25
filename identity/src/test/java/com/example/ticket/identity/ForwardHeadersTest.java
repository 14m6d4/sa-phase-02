package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Verifies real Tomcat honors {@code X-Forwarded-For} from the internal gateway ({@code server.forward-headers-strategy=native})
 * so per-IP login rate limits isolate distinct forwarded clients instead of collapsing everyone onto the gateway IP.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@Import(TestcontainersConfiguration.class)
class ForwardHeadersTest {

	@LocalServerPort
	int apiPort;

	@Test
	void tomcatAppliesForwardedClientIpToPerIpLoginRateLimit() {
		var http = RestClient.builder()
			.baseUrl("http://127.0.0.1:" + apiPort)
			.defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
			.build();
		String blockedClient = "198.51.100.210";
		String otherClient = "198.51.100.211";

		for (int i = 0; i < 10; i++) {
			var res = login(http, "fwd-" + i + "-" + UUID.randomUUID() + "@example.com", blockedClient);
			assertThat(res.getStatusCode().value()).isEqualTo(401);
		}
		assertThat(login(http, "fwd-11-" + UUID.randomUUID() + "@example.com", blockedClient).getStatusCode().value())
			.isEqualTo(429);
		// Another client IP behind the same loopback proxy is unaffected
		assertThat(login(http, "fwd-other-" + UUID.randomUUID() + "@example.com", otherClient).getStatusCode().value())
			.isEqualTo(401);
	}

	private static ResponseEntity<Void> login(RestClient http, String email, String forwardedFor) {
		return http.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.header("X-Forwarded-For", forwardedFor)
			.body("{\"email\":\"%s\",\"password\":\"wrong\"}".formatted(email))
			.retrieve()
			.toBodilessEntity();
	}
}
