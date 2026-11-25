package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.DriverManager;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.tracing.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;

/** The trace started at the gateway continues in catalogue and its id reaches the logs. */
@SpringBootTest(properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false",
		"spring.kafka.listener.auto-startup=false" })
@AutoConfigureMockMvc
@AutoConfigureTracing
@AutoConfigureMetrics
@Import(CatalogueObservabilityTest.Spans.class)
@ExtendWith(OutputCaptureExtension.class)
class CatalogueObservabilityTest {

	static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

	static final String GATEWAY_SPAN = "00f067aa0ba902b7";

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

	@Autowired
	MockMvcTester mvc;

	@Autowired
	InMemorySpanExporter spans;

	@Autowired
	Tracer tracer;

	@Test
	void continuesTheGatewayTrace() {
		assertThat(mvc.get().uri("/api/v1/events").header("traceparent", "00-" + TRACE + "-" + GATEWAY_SPAN + "-01"))
			.hasStatus(200);
		await().untilAsserted(() -> assertThat(spans.getFinishedSpanItems()).anySatisfy(span -> {
			assertThat(span.getTraceId()).isEqualTo(TRACE);
			assertThat(span.getParentSpanId()).isEqualTo(GATEWAY_SPAN);
		}));
	}

	@Test
	void logsAreJsonCarryingTheTraceId(CapturedOutput output) {
		var span = tracer.nextSpan().start();
		try (var ignored = tracer.withSpan(span)) {
			LoggerFactory.getLogger(CatalogueObservabilityTest.class).info("correlated");
		}
		finally {
			span.end();
		}
		assertThat(output.getOut().lines().filter(l -> l.contains("correlated")))
			.singleElement()
			.asString()
			.startsWith("{")
			.contains(span.context().traceId());
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Spans {

		@Bean
		InMemorySpanExporter inMemorySpanExporter() {
			return InMemorySpanExporter.create();
		}
	}
}
