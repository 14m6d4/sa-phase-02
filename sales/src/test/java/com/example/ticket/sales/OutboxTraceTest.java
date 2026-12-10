package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.sales.adapter.messaging.OutboxRelay;

import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;

/** #39: the trace of the request that wrote an outbox row continues in the Kafka record the relay sends later. */
@SpringBootTest(properties = { "management.tracing.export.otlp.enabled=false", "sales.outbox.enabled=true",
		"sales.outbox.scheduling=false", "sales.outbox.topic=" + OutboxTraceTest.TOPIC })
@AutoConfigureMockMvc
@AutoConfigureTracing
@Import({ TestcontainersConfiguration.class, OutboxTraceTest.Infrastructure.class })
class OutboxTraceTest {

	static final String TOPIC = "outbox-trace-test";
	static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
	static final String GATEWAY_SPAN = "00f067aa0ba902b7";

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	OutboxRelay relay;

	@Autowired
	KafkaContainer kafka;

	@Autowired
	InMemorySpanExporter spans;

	@BeforeEach
	void clean() {
		jdbc.sql("UPDATE outbox SET published_at = now() WHERE published_at IS NULL").update();
		spans.reset();
	}

	@Test
	void relayedRecordContinuesTheTraceOfTheOrderRequest() {
		long event = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Traced', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
		long seat = jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, 'T1') RETURNING id").param("e", event)
			.query(Long.class).single();

		assertThat(mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.access(1))
			.header("traceparent", "00-" + TRACE + "-" + GATEWAY_SPAN + "-01")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(event, seat))).hasStatus(201);
		String stored = jdbc.sql("SELECT traceparent FROM outbox WHERE event_id = :e").param("e", event)
			.query(String.class).single();
		assertThat(stored).startsWith("00-" + TRACE + "-").doesNotContain(GATEWAY_SPAN); // a span of sales

		relay.poll();

		ConsumerRecord<String, String> record = recordOf(event);
		String header = new String(record.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8);
		assertThat(header).startsWith("00-" + TRACE + "-");
		await().untilAsserted(() -> assertThat(spans.getFinishedSpanItems())
			.filteredOn(span -> span.getName().equals("outbox publish"))
			.singleElement()
			.satisfies(span -> {
				assertThat(span.getTraceId()).isEqualTo(TRACE);
				assertThat(span.getParentSpanId()).isEqualTo(stored.split("-")[2]);
			}));
	}

	@Test
	void rowWithoutATraceIsStillPublished() {
		long event = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Untraced', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
		jdbc.sql("INSERT INTO outbox (event_id, payload) VALUES (:e, '{}')").param("e", event).update();

		relay.poll();

		assertThat(recordOf(event).value()).isEqualTo("{}");
		assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_id = :e AND published_at IS NULL")
			.param("e", event).query(Integer.class).single()).isZero();
	}

	private ConsumerRecord<String, String> recordOf(long event) {
		var config = Map.<String, Object>of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
				ConsumerConfig.GROUP_ID_CONFIG, "outbox-trace-" + UUID.randomUUID(),
				ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
			consumer.subscribe(List.of(TOPIC));
			List<ConsumerRecord<String, String>> found = new ArrayList<>();
			await().atMost(Duration.ofSeconds(30)).until(() -> {
				consumer.poll(Duration.ofMillis(500)).forEach(r -> {
					if (r.key().equals(Long.toString(event))) {
						found.add(r);
					}
				});
				return !found.isEmpty();
			});
			return found.getFirst();
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Infrastructure {

		@Bean
		@ServiceConnection
		KafkaContainer kafkaContainer() {
			return new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
		}

		@Bean
		NewTopic outboxTraceTopic() {
			return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
		}

		@Bean
		InMemorySpanExporter inMemorySpanExporter() {
			return InMemorySpanExporter.create();
		}
	}
}
