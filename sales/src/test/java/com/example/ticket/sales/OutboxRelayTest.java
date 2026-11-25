package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.ProducerFactory;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.adapter.messaging.OutboxRelay;

@SpringBootTest(properties = { "sales.outbox.enabled=true", "sales.outbox.scheduling=false",
		"sales.outbox.poll-budget=2s", "sales.outbox.topic=outbox-relay-test",
		"spring.kafka.producer.properties.max.request.size=1048576",
		"spring.kafka.producer.properties.interceptor.classes=com.example.ticket.sales.OutboxRelayTest$BlockingProducerInterceptor",
		"spring.kafka.producer.properties.metadata.max.age.ms=1000",
		"spring.kafka.producer.properties.reconnect.backoff.ms=100",
		"spring.kafka.producer.properties.reconnect.backoff.max.ms=500" })
@Import({ TestcontainersConfiguration.class, OutboxRelayTest.KafkaConfiguration.class })
public class OutboxRelayTest {

	private static final AtomicLong blockedEvent = new AtomicLong(Long.MIN_VALUE);

	private static volatile CountDownLatch blocked = new CountDownLatch(0);

	private static volatile CountDownLatch released = new CountDownLatch(0);

	@Autowired
	OutboxRelay relay;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	javax.sql.DataSource dataSource;

	@Autowired
	KafkaContainer kafka;

	@Autowired
	KafkaAdmin kafkaAdmin;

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
				.withStartupTimeout(Duration.ofMinutes(2));
		}
	}

	@BeforeEach
	void reset() throws Exception {
		disarm();
		resumeBroker();
		awaitBroker();
		kafkaAdmin.clusterId();
		createTopic();
		jdbc.sql("TRUNCATE outbox RESTART IDENTITY").update();
	}

	@AfterEach
	void cleanup() {
		disarm();
		resumeBroker();
	}

	@Test
	void replaysCommittedRowsAfterBrokerOutage() throws Exception {
		long event = newEvent();
		enqueue(event, 1);
		enqueue(event, 2);
		enqueue(event, 3);

		kafkaAdmin.setClusterId(null);
		// A fresh producer makes the paused send fail before enqueue, so this test has no ambiguous duplicate.
		producerFactory.reset();
		kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
		Duration coldPoll;
		try {
			long start = System.nanoTime();
			relay.poll();
			coldPoll = Duration.ofNanos(System.nanoTime() - start);
			System.out.println("cold paused relay poll: " + coldPoll.toMillis() + " ms");
			assertThat(coldPoll).isLessThan(Duration.ofSeconds(10));
			assertThat(pending(event)).containsExactly(1L, 2L, 3L);
		}
		finally {
			kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
		}

		awaitBroker();
		awaitPublished(event, 3);

		var records = drain(Set.of(event), Duration.ofSeconds(2));
		assertThat(records).extracting(ConsumerRecord::key).containsOnly(Long.toString(event));
		assertThat(versions(records, event)).containsExactly(1L, 2L, 3L);
	}

	@Test
	void serializesRelaysForTheSameEvent() throws Exception {
		long eventA = newEvent();
		long eventB = newEvent();
		enqueue(eventA, 100);
		enqueue(eventA, 300);
		enqueue(eventB, 400);

		arm(eventA);
		CompletableFuture<Void> first = CompletableFuture.runAsync(relay::poll);
		try {
			assertThat(blocked.await(20, TimeUnit.SECONDS)).isTrue();
			enqueue(eventA, 200);

			relay.poll();

			assertThat(pending(eventA)).containsExactly(100L, 200L, 300L);
			assertThat(published(eventA)).isEmpty();
			assertThat(published(eventB)).containsExactly(400L);
		}
		finally {
			disarm();
		}
		first.get(30, TimeUnit.SECONDS);

		assertThat(published(eventA)).containsExactly(100L, 300L);
		assertThat(pending(eventA)).containsExactly(200L);

		relay.poll();

		assertThat(published(eventA)).containsExactly(100L, 200L, 300L);
		assertThat(pending(eventA)).isEmpty();

		var records = drain(Set.of(eventA, eventB), Duration.ofSeconds(2));
		assertThat(records).extracting(ConsumerRecord::key)
			.containsExactlyInAnyOrder(Long.toString(eventA), Long.toString(eventA), Long.toString(eventA),
					Long.toString(eventB));
		assertThat(versions(records, eventA)).containsExactly(100L, 300L, 200L);
		assertThat(versions(records, eventB)).containsExactly(400L);
	}

	@Test
	void ignoresUncommittedRows() throws Exception {
		long event = newEvent();
		String payload = payload(event, 1);

		try (Connection other = dataSource.getConnection()) {
			other.setAutoCommit(false);
			try (PreparedStatement insert = other
				.prepareStatement("INSERT INTO outbox (id, event_id, payload) VALUES (?, ?, ?)")) {
				insert.setLong(1, 1);
				insert.setLong(2, event);
				insert.setString(3, payload);
				insert.executeUpdate();
			}

			relay.poll();

			assertThat(drain(Set.of(event), Duration.ofSeconds(1))).isEmpty();
			assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE id = 1 AND event_id = :event")
				.param("event", event)
				.query(Long.class)
				.single()).isZero();

			other.commit();
		}

		relay.poll();

		assertThat(published(event)).containsExactly(1L);
		assertThat(versions(drain(Set.of(event), Duration.ofSeconds(2)), event)).containsExactly(1L);
	}

	@Test
	void commitsAcknowledgedPrefixWhenASendFails() throws Exception {
		long event = newEvent();
		enqueue(event, 1);
		insert(event, 2, "x".repeat(2 * 1024 * 1024));
		enqueue(event, 3);

		relay.poll();

		assertThat(published(event)).containsExactly(1L);
		assertThat(pending(event)).containsExactly(2L, 3L);
		assertThat(versions(drain(Set.of(event), Duration.ofSeconds(2)), event)).containsExactly(1L);

		jdbc.sql("UPDATE outbox SET payload = :payload WHERE id = 2 AND event_id = :event")
			.param("payload", payload(event, 2))
			.param("event", event)
			.update();
		relay.poll();

		assertThat(published(event)).containsExactly(1L, 2L, 3L);
		assertThat(versions(drain(Set.of(event), Duration.ofSeconds(2)), event)).containsExactly(1L, 2L, 3L);
	}

	@Test
	void boundsPollLockWaits() throws Exception {
		long event = newEvent();
		enqueue(event, 1);

		try (Connection other = dataSource.getConnection()) {
			other.setAutoCommit(false);
			other.createStatement().execute("LOCK TABLE outbox IN ACCESS EXCLUSIVE MODE");
			assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThatThrownBy(relay::poll)
				.isInstanceOf(DataAccessException.class));
			other.rollback();
		}
	}

	@Test
	void rollsBackWhenThePollThreadIsInterrupted() throws Exception {
		long event = newEvent();
		enqueue(event, 1);

		arm(event);
		Thread poller = Thread.ofVirtual().start(relay::poll);
		try {
			assertThat(blocked.await(20, TimeUnit.SECONDS)).isTrue();
			poller.interrupt();
			poller.join(5000);
			assertThat(poller.isAlive()).isFalse();
			assertThat(pending(event)).containsExactly(1L);
			assertThat(published(event)).isEmpty();
		}
		finally {
			disarm();
		}
	}

	@Test
	void publishesAgainWhenAcknowledgedRowCouldNotBeMarked() throws Exception {
		long event = newEvent();
		enqueue(event, 1);
		jdbc.sql("""
				CREATE FUNCTION outbox_mark_failure() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN RAISE EXCEPTION 'mark failure'; END $$
				""").update();
		jdbc.sql("""
				CREATE TRIGGER outbox_mark_failure BEFORE UPDATE ON outbox
				FOR EACH ROW EXECUTE FUNCTION outbox_mark_failure()
				""").update();
		try {
			assertThatThrownBy(relay::poll).isInstanceOf(RuntimeException.class);
			assertThat(pending(event)).containsExactly(1L);
			assertThat(versions(drain(Set.of(event), Duration.ofSeconds(2)), event)).containsExactly(1L);
		}
		finally {
			jdbc.sql("DROP TRIGGER IF EXISTS outbox_mark_failure ON outbox").update();
			jdbc.sql("DROP FUNCTION IF EXISTS outbox_mark_failure()").update();
		}

		relay.poll();

		assertThat(published(event)).containsExactly(1L);
		var records = drain(Set.of(event), Duration.ofSeconds(2));
		assertThat(records).extracting(ConsumerRecord::key)
			.containsExactly(Long.toString(event), Long.toString(event));
		assertThat(versions(records, event)).containsExactly(1L, 1L);
	}

	private long newEvent() {
		return jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Relay', 'ON_SALE', now() + interval '1 day', 4) RETURNING id
				""").query(Long.class).single();
	}

	private void enqueue(long eventId, long version) {
		insert(eventId, version, payload(eventId, version));
	}

	private void insert(long eventId, long version, String payload) {
		jdbc.sql("INSERT INTO outbox (id, event_id, payload) VALUES (:id, :event, :payload)")
			.param("id", version)
			.param("event", eventId)
			.param("payload", payload)
			.update();
	}

	private String payload(long eventId, long version) {
		return OrderStateChanged.toJson(new OrderStateChanged(eventId, version, version + 1000, 1,
				OrderStateChanged.Status.PENDING, List.of(1L), Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:10:30Z")));
	}

	private List<Long> pending(long eventId) {
		return jdbc.sql("SELECT id FROM outbox WHERE event_id = :event AND published_at IS NULL ORDER BY id")
			.param("event", eventId)
			.query(Long.class)
			.list();
	}

	private List<Long> published(long eventId) {
		return jdbc.sql("SELECT id FROM outbox WHERE event_id = :event AND published_at IS NOT NULL ORDER BY id")
			.param("event", eventId)
			.query(Long.class)
			.list();
	}

	private void awaitPublished(long eventId, int count) {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (System.nanoTime() < deadline) {
			relay.poll();
			if (published(eventId).size() == count) {
				return;
			}
			sleep(100);
		}
		fail("outbox rows of Event %d were not published after the broker returned".formatted(eventId));
	}

	private void createTopic() throws Exception {
		try (Admin admin = Admin.create(Map.<String, Object>of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
				kafka.getBootstrapServers(), AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000,
				AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10_000))) {
			try {
				admin
					.createTopics(List.of(new NewTopic(topic, 6, (short) 1).configs(
							Map.of("cleanup.policy", "delete", "retention.ms", "-1", "retention.bytes", "-1"))))
					.all()
					.get(10, TimeUnit.SECONDS);
			}
			catch (java.util.concurrent.ExecutionException e) {
				if (!(e.getCause() instanceof TopicExistsException)) {
					throw e;
				}
			}
		}
	}

	private void awaitBroker() {
		try (Admin admin = Admin.create(Map.<String, Object>of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
				kafka.getBootstrapServers(), AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 1_000,
				AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 2_000))) {
			long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
			while (System.nanoTime() < deadline) {
				try {
					admin.describeCluster().nodes().get(2, TimeUnit.SECONDS);
					return;
				}
				catch (Exception e) {
					sleep(200);
				}
			}
			fail("Kafka broker did not become ready");
		}
	}

	private void resumeBroker() {
		try {
			kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
		}
		catch (Exception ignored) {
		}
	}

	/**
	 * Reads matching records until the topic is quiet for {@code quiet}, so a late duplicate is visible.
	 */
	private List<ConsumerRecord<String, String>> drain(Set<Long> eventIds, Duration quiet) {
		Properties properties = new Properties();
		properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
		properties.put(ConsumerConfig.GROUP_ID_CONFIG, "outbox-relay-test-" + UUID.randomUUID());
		properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
		try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
			consumer.subscribe(List.of(topic));
			List<ConsumerRecord<String, String>> found = new ArrayList<>();
			long deadline = System.nanoTime() + quiet.toNanos();
			while (System.nanoTime() < deadline) {
				int before = found.size();
				for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(100))) {
					if (eventIds.contains(Long.parseLong(record.key()))) {
						found.add(record);
					}
				}
				if (found.size() > before) {
					deadline = System.nanoTime() + quiet.toNanos();
				}
			}
			return found;
		}
	}

	private List<Long> versions(List<ConsumerRecord<String, String>> records, long eventId) {
		return records.stream()
			.filter(record -> record.key().equals(Long.toString(eventId)))
			.map(record -> OrderStateChanged.fromJson(record.value()).eventVersion())
			.toList();
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	private static void arm(long eventId) {
		blockedEvent.set(eventId);
		blocked = new CountDownLatch(1);
		released = new CountDownLatch(1);
	}

	private static void disarm() {
		released.countDown();
		blockedEvent.set(Long.MIN_VALUE);
		blocked = new CountDownLatch(0);
	}

	public static class BlockingProducerInterceptor implements ProducerInterceptor<String, String> {

		@Override
		public ProducerRecord<String, String> onSend(ProducerRecord<String, String> record) {
			if (Long.toString(blockedEvent.get()).equals(record.key())) {
				CountDownLatch entered = blocked;
				CountDownLatch gate = released;
				entered.countDown();
				try {
					gate.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			return record;
		}

		@Override
		public void onAcknowledgement(RecordMetadata metadata, Exception exception) {
		}

		@Override
		public void close() {
		}

		@Override
		public void configure(Map<String, ?> configs) {
		}
	}
}
