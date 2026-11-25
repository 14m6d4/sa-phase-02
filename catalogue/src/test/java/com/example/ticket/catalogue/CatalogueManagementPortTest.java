package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Prometheus scrapes the management port; the API port, behind the gateway, serves no actuator. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false",
				"spring.kafka.listener.auto-startup=false" })
@AutoConfigureMetrics
class CatalogueManagementPortTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	static {
		POSTGRES.start();
		try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); var statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void database(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", () -> "catalogue");
		registry.add("spring.datasource.password", () -> "catalogue");
	}

	@LocalServerPort
	int apiPort;

	@LocalManagementPort
	int managementPort;

	@Test
	void metricsAreScrapedOnTheManagementPortOnly() {
		var http = RestClient.builder().defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
		http.get().uri("http://localhost:" + apiPort + "/api/v1/events").retrieve().toBodilessEntity();

		var scraped = http.get().uri("http://localhost:" + managementPort + "/actuator/prometheus").retrieve()
			.toEntity(String.class);
		assertThat(scraped.getStatusCode().value()).isEqualTo(200);
		assertThat(scraped.getBody()).contains("http_server_requests_seconds_bucket{").contains("uri=\"/api/v1/events\"");
		assertThat(http.get().uri("http://localhost:" + managementPort + "/actuator/health").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(200);

		assertThat(http.get().uri("http://localhost:" + apiPort + "/actuator/prometheus").retrieve()
			.toBodilessEntity().getStatusCode().value()).isEqualTo(404);
	}
}
