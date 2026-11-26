package com.example.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

/** Prometheus scrapes the management port; the API port serves only the stub's own charge and /health endpoints. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "management.server.port=0", "stub.latency=0ms" })
@AutoConfigureMetrics
class ManagementPortTest {

	@LocalServerPort
	int apiPort;

	@LocalManagementPort
	int managementPort;

	@Test
	void metricsAreScrapedOnTheManagementPortOnly() {
		var http = RestClient.builder().defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();

		assertThat(http.post().uri("http://localhost:" + apiPort + "/charges/42").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(200);
		assertThat(http.get().uri("http://localhost:" + apiPort + "/health").retrieve()
			.toEntity(String.class).getBody()).contains("\"status\":\"UP\"");

		var scraped = http.get().uri("http://localhost:" + managementPort + "/actuator/prometheus").retrieve()
			.toEntity(String.class);
		assertThat(scraped.getStatusCode().value()).isEqualTo(200);
		assertThat(scraped.getBody()).contains("http_server_requests_seconds_bucket{").contains("uri=\"/charges/{key}\"");
		assertThat(http.get().uri("http://localhost:" + managementPort + "/actuator/health").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(200);

		assertThat(http.get().uri("http://localhost:" + apiPort + "/actuator/prometheus").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(404);
		assertThat(http.get().uri("http://localhost:" + apiPort + "/actuator/health").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(404);
	}
}
