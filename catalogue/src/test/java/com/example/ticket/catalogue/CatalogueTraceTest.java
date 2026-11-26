package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.events.EventSnapshot;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;

/** #39: a sales record carrying a trace context is consumed inside that trace, so one trace reaches catalogue. */
@SpringBootTest(properties = "management.tracing.export.otlp.enabled=false")
@AutoConfigureTracing
@Import(CatalogueTraceTest.Spans.class)
class CatalogueTraceTest {

	static final String TRACE = "0af7651916cd43dd8448eb211c80319c";
	static final String RELAY_SPAN = "b7ad6b7169203331";

	private static final String TOPIC = "catalogue-trace-" + UUID.randomUUID();

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18"));

	private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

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
		KAFKA.start();
		try (var admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
			admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(10, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", () -> "catalogue");
		registry.add("spring.datasource.password", () -> "catalogue");
		registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
		registry.add("catalogue.kafka.topic", () -> TOPIC);
		registry.add("spring.kafka.consumer.group-id", () -> "catalogue-trace-" + UUID.randomUUID());
		registry.add("spring.kafka.listener.concurrency", () -> "1");
	}

	@Autowired
	InMemorySpanExporter spans;

	@Autowired
	MeterRegistry meters;

	@Test
	void consumesASalesRecordInsideItsTrace() throws Exception {
		Instant starts = Instant.parse("2099-01-01T19:00:00Z");
		var snapshot = new EventSnapshot(77, 1, "Traced", null, null, "Arena", null, starts, starts.plusSeconds(3600),
				EventSnapshot.Status.ON_SALE, 4, 10, 1, false,
				List.of(new EventSnapshot.Zone(77, "General Admission", 0.0, List.of(new EventSnapshot.Seat(1, 1, 1)))));
		var record = new ProducerRecord<>(TOPIC, snapshot.partitionKey(), EventSnapshot.toJson(snapshot));
		record.headers().add("traceparent", ("00-" + TRACE + "-" + RELAY_SPAN + "-01").getBytes(StandardCharsets.UTF_8));
		try (var producer = new KafkaProducer<>(Map.<String, Object>of(
				ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()), new StringSerializer(),
				new StringSerializer())) {
			producer.send(record).get(10, TimeUnit.SECONDS);
		}

		await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(spans.getFinishedSpanItems())
			.anySatisfy(span -> {
				assertThat(span.getTraceId()).isEqualTo(TRACE);
				assertThat(span.getParentSpanId()).isEqualTo(RELAY_SPAN);
			}));
		// the hot-sale dashboard's consumer lag panel reads this one
		assertThat(meters.find("kafka.consumer.fetch.manager.records.lag.max").gauges()).isNotEmpty();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Spans {

		@Bean
		InMemorySpanExporter inMemorySpanExporter() {
			return InMemorySpanExporter.create();
		}
	}
}
