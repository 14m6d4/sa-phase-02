package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.sales.adapter.messaging.OutboxRelay;

@SpringBootTest(properties = { "sales.outbox.enabled=true", "sales.outbox.scheduling=false",
		"sales.outbox.topic=event-snapshot-relay-test" })
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, EventSnapshotRelayTest.KafkaConfiguration.class })
class EventSnapshotRelayTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	OutboxRelay relay;

	@Autowired
	KafkaContainer kafka;

	@Autowired
	ProducerFactory<?, ?> producerFactory;

	@Value("${sales.outbox.topic}")
	String topic;

	@TestConfiguration(proxyBeanMethods = false)
	static class KafkaConfiguration {

		@Bean
		@ServiceConnection
		KafkaContainer kafkaContainer() {
			return new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"))
				.withEnv("KAFKA_MESSAGE_MAX_BYTES", "16777216")
				.withStartupTimeout(Duration.ofMinutes(2));
		}
	}

	@Test
	void publishesASnapshotLargerThanKafkasPreviousDefault() throws Exception {
		createTopic();
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"name":"Large Gala","venue":"Grand Hall","startsAt":"2099-01-01T19:00:00Z",
					 "endsAt":"2099-01-01T22:00:00Z","totalSeats":100000}
					""")
			.exchange();
		assertThat(result).hasStatus(201);
		long event = id(result);

		String payload = jdbc.sql("SELECT payload FROM outbox WHERE event_id = :event").param("event", event)
			.query(String.class).single();
		int bytes = payload.getBytes(StandardCharsets.UTF_8).length;
		assertThat(bytes).isGreaterThan(1024 * 1024).isLessThan(12 * 1024 * 1024);
		assertThat(producerFactory.getConfigurationProperties().get("max.request.size").toString()).isEqualTo("16777216");
		assertThat(brokerLimit()).isEqualTo("16777216");
		assertThat(topicLimit()).isEqualTo("16777216");

		await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
			relay.poll();
			assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_id = :event AND published_at IS NOT NULL")
				.param("event", event)
				.query(Long.class)
				.single()).isEqualTo(1);
		});

		var record = read(event);
		assertThat(record.value()).isEqualTo(payload);
		var snapshot = EventSnapshot.fromJson(record.value());
		assertThat(snapshot.eventId()).isEqualTo(event);
		assertThat(snapshot.zones()).singleElement()
			.satisfies(zone -> assertThat(zone.seats()).hasSize(100_000));
	}

	private void createTopic() throws Exception {
		try (Admin admin = admin()) {
			admin.createTopics(List.of(new NewTopic(topic, 6, (short) 1).configs(Map.of("cleanup.policy", "delete",
					"retention.ms", "-1", "retention.bytes", "-1", "max.message.bytes", "16777216"))))
				.all()
				.get(10, TimeUnit.SECONDS);
		}
	}

	private String brokerLimit() throws Exception {
		try (Admin admin = admin()) {
			int id = admin.describeCluster().nodes().get(10, TimeUnit.SECONDS).iterator().next().id();
			var resource = new ConfigResource(ConfigResource.Type.BROKER, Integer.toString(id));
			return admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource)
				.get("message.max.bytes").value();
		}
	}

	private String topicLimit() throws Exception {
		var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
		try (Admin admin = admin()) {
			return admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource)
				.get("max.message.bytes").value();
		}
	}

	private ConsumerRecord<String, String> read(long eventId) {
		Properties properties = new Properties();
		properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
		properties.put(ConsumerConfig.GROUP_ID_CONFIG, "event-snapshot-test-" + UUID.randomUUID());
		properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
		properties.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, 20_000_000);
		properties.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, 20_000_000);
		try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
			consumer.subscribe(List.of(topic));
			long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
			while (System.nanoTime() < deadline) {
				for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
					if (record.key().equals(Long.toString(eventId))) {
						return record;
					}
				}
			}
		}
		throw new AssertionError("snapshot was not delivered to Kafka");
	}

	private Admin admin() {
		return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
				AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG,
				10_000));
	}

	private static long id(MvcTestResult result) {
		var body = new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
		return Long.parseLong(com.jayway.jsonpath.JsonPath.read(body, "$.id").toString());
	}
}
