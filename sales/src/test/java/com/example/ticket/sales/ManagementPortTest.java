package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

/** Prometheus scrapes the management port without a token; the API port, behind the gateway, serves no actuator. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@AutoConfigureMetrics
@Import(TestcontainersConfiguration.class)
class ManagementPortTest {

	@LocalServerPort
	int apiPort;

	@LocalManagementPort
	int managementPort;

	@Test
	void metricsAreScrapedOnTheManagementPortOnly() {
		var http = RestClient.builder().defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
		http.post().uri("http://localhost:" + apiPort + "/api/v1/orders")
			.header("Authorization", "Bearer " + TestTokens.access(1))
			.header("Content-Type", "application/json").body("{\"eventId\":-1,\"seatIds\":[-1]}")
			.retrieve().toBodilessEntity();

		var scraped = http.get().uri("http://localhost:" + managementPort + "/actuator/prometheus").retrieve()
			.toEntity(String.class);
		assertThat(scraped.getStatusCode().value()).isEqualTo(200);
		assertThat(scraped.getBody()).contains("http_server_requests_seconds_bucket{").contains("uri=\"/api/v1/orders\"")
			.containsPattern("(?m)^sales_outbox_pending(\\{[^}]*\\})? \\d"); // relay lag, hot-sale dashboard (#39)
		assertThat(http.get().uri("http://localhost:" + managementPort + "/actuator/health").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(200);

		assertThat(http.get().uri("http://localhost:" + apiPort + "/actuator/prometheus").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(401);
	}
}
