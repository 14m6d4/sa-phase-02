package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.tracing.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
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
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** The trace started at the gateway continues in sales, its id reaches the logs, and requests are metered. */
@SpringBootTest(properties = "management.tracing.export.otlp.enabled=false")
@AutoConfigureMockMvc
@AutoConfigureTracing
@AutoConfigureMetrics
@Import({ TestcontainersConfiguration.class, ObservabilityTest.Spans.class })
@ExtendWith(OutputCaptureExtension.class)
class ObservabilityTest {

	static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
	static final String GATEWAY_SPAN = "00f067aa0ba902b7";

	@Autowired
	MockMvcTester mvc;

	@Autowired
	InMemorySpanExporter spans;

	@Autowired
	Tracer tracer;

	@Test
	void continuesTheGatewayTrace() {
		assertThat(mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.valid(1))
			.header("traceparent", "00-" + TRACE + "-" + GATEWAY_SPAN + "-01")
			.contentType(MediaType.APPLICATION_JSON).content("{\"eventId\":-1,\"seatIds\":[-1]}"))
			.hasStatus4xxClientError();
		await().untilAsserted(() -> assertThat(spans.getFinishedSpanItems())
			.anySatisfy(span -> {
				assertThat(span.getTraceId()).isEqualTo(TRACE);
				assertThat(span.getParentSpanId()).isEqualTo(GATEWAY_SPAN);
			}));
	}

	@Test
	void logsAreJsonCarryingTheTraceId(CapturedOutput output) {
		var span = tracer.nextSpan().start();
		try (var ignored = tracer.withSpan(span)) {
			LoggerFactory.getLogger(ObservabilityTest.class).info("correlated");
		}
		finally {
			span.end();
		}
		assertThat(output.getOut().lines().filter(l -> l.contains("correlated")))
			.singleElement().asString()
			.startsWith("{").contains(span.context().traceId());
	}

	@Test
	void requestsAreExposedToPrometheus() {
		mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.valid(1))
			.contentType(MediaType.APPLICATION_JSON).content("{\"eventId\":-1,\"seatIds\":[-1]}").exchange();
		assertThat(mvc.get().uri("/actuator/prometheus")).hasStatusOk()
			.bodyText().contains("http_server_requests_seconds_bucket{").contains("uri=\"/api/v1/orders\"");
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Spans {

		@Bean
		InMemorySpanExporter inMemorySpanExporter() {
			return InMemorySpanExporter.create();
		}
	}
}
