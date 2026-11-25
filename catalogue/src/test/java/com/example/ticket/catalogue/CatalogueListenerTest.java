package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.catalogue.domain.CatalogueReader;
import com.example.ticket.catalogue.domain.OrderProjection;
import com.example.ticket.catalogue.domain.SeatStatus;
import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;

@SpringBootTest(properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false" })
@Import(CatalogueListenerTest.FailureConfiguration.class)
class CatalogueListenerTest {

	private static final String TOPIC = "catalogue-listener-" + UUID.randomUUID();

	private static final String GROUP = "catalogue-listener-" + UUID.randomUUID();

	private static final int PARTITIONS = 12;

	private static final Instant EVENT_START = Instant.parse("2099-01-01T19:00:00Z");

	private static final AtomicBoolean FAIL_AFTER_COMMIT = new AtomicBoolean();

	private static final AtomicInteger APPLICATIONS = new AtomicInteger();

	private static final AtomicInteger FAILURES = new AtomicInteger();

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"))
		.withEnv("KAFKA_MESSAGE_MAX_BYTES", "16777216")
		.withStartupTimeout(Duration.ofMinutes(2));

	static {
		POSTGRES.start();
		try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); Statement statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
		KAFKA.start();
		try (Admin admin = admin()) {
			admin.createTopics(List.of(
					new NewTopic(TOPIC, PARTITIONS, (short) 1).configs(Map.of("max.message.bytes", "16777216"))))
				.all()
				.get(10, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@Autowired
	JdbcClient jdbc;

	@Autowired
	CatalogueReader catalogue;

	@Autowired
	ConsumerFactory<?, ?> consumers;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", () -> "catalogue");
		registry.add("spring.datasource.password", () -> "catalogue");
		registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
		registry.add("catalogue.kafka.topic", () -> TOPIC);
		registry.add("spring.kafka.consumer.group-id", () -> GROUP);
		registry.add("spring.kafka.listener.concurrency", () -> Integer.toString(PARTITIONS));
		registry.add("spring.kafka.consumer.properties.max.partition.fetch.bytes", () -> "16777216");
		registry.add("spring.kafka.consumer.properties.fetch.max.bytes", () -> "16777216");
	}

	@org.junit.jupiter.api.BeforeEach
	void awaitOneConsumerPerPartition() throws Exception {
		try (Admin admin = admin()) {
			long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
			while (System.nanoTime() < deadline) {
				try {
					var members = admin.describeConsumerGroups(List.of(GROUP))
						.all()
						.get(10, TimeUnit.SECONDS)
						.get(GROUP)
						.members();
					if (members.size() == PARTITIONS && members.stream()
						.allMatch(member -> member.assignment().topicPartitions().size() == 1)) {
						return;
					}
				}
				catch (java.util.concurrent.ExecutionException e) {
					if (!(e.getCause() instanceof org.apache.kafka.common.errors.GroupIdNotFoundException)) {
						throw e;
					}
				}
				sleep(200);
			}
		}
		fail("the listener did not settle on one consumer per partition");
	}

	@Test
	void appliesBothRecordShapesAndConvergesOnDuplicatesAndOutOfOrderChanges() {
		publish(0, "7100", extra(EventSnapshot.toJson(
				snapshot(7100, 100, seat(71001, 1), seat(71002, 2)))));

		publish(0, "7100", extra(order(7100, 200, 71000, OrderStateChanged.Status.PENDING, List.of(71001L),
				Instant.now().plusSeconds(600))));
		publish(0, "7100", extra(order(7100, 200, 71000, OrderStateChanged.Status.PENDING, List.of(71001L),
				Instant.now().plusSeconds(600))));
		publish(0, "7100", order(7100, 150, 71001, OrderStateChanged.Status.PENDING, List.of(71002L),
				Instant.now().plusSeconds(600)));

		await("both Pending seats", Duration.ofSeconds(30), () -> "PENDING".equals(seatState(7100, 71001))
				&& "PENDING".equals(seatState(7100, 71002)));
		assertThat(seatVersion(7100, 71001)).isEqualTo(200L);
		assertThat(seatVersion(7100, 71002)).isEqualTo(150L);

		publish(0, "7100", order(7100, 300, 71000, OrderStateChanged.Status.PAID, List.of(71001L), null));

		await("the Paid Seat", Duration.ofSeconds(30), () -> "SOLD".equals(seatState(7100, 71001)));
		assertThat(seatVersion(7100, 71002)).isEqualTo(150L);
		assertThat(orderStatus(7100, 71000)).isEqualTo("PAID");
		assertThat(orderStatus(7100, 71001)).isEqualTo("PENDING");
		assertThat(jdbc.sql("SELECT name FROM event_definition WHERE event_id = 7100").query(String.class).single())
			.isEqualTo("Rock 100% Live");
		assertThat(status(7100, 71001)).isEqualTo(SeatStatus.SOLD);
		assertThat(status(7100, 71002)).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void showsALegacyPendingClaimAsHeldUntilANewerChangeReplacesIt() {
		publish(1, "7200", EventSnapshot.toJson(snapshot(7200, 100, seat(72001, 1))));
		String legacy = """
				{"eventId":7200,"eventVersion":200,"orderId":72000,"customerId":1,"status":"PENDING",
				 "seatIds":[72001],"occurredAt":"2099-01-01T19:00:00Z"}
				""";
		assertThat(legacy).doesNotContain("claimedUntil");

		publish(1, "7200", legacy);

		await("the legacy Pending claim", Duration.ofSeconds(30), () -> "PENDING".equals(seatState(7200, 72001)));
		assertThat(seatDeadline(7200, 72001)).isNull();
		assertThat(orderDeadline(7200, 72000)).isNull();
		assertThat(status(7200, 72001)).isEqualTo(SeatStatus.HELD);

		publish(1, "7200", order(7200, 201, 72000, OrderStateChanged.Status.EXPIRED, List.of(72001L), null));

		await("the newer release", Duration.ofSeconds(30), () -> "AVAILABLE".equals(seatState(7200, 72001)));
		assertThat(status(7200, 72001)).isEqualTo(SeatStatus.AVAILABLE);
	}

	@Test
	void blocksItsOffsetOnMalformedInputAndDoesNotLetAValidRecordPassIt() {
		publish(2, "7300", order(7300, 100, 73000, OrderStateChanged.Status.PENDING, List.of(73001L),
				Instant.now().plusSeconds(600)));
		await("the marker before the malformed record", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7300, 73001)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(2) == 1);

		publish(2, "7300", "{");
		publish(2, "7300", order(7300, 300, 73001, OrderStateChanged.Status.PENDING, List.of(73002L),
				Instant.now().plusSeconds(600)));

		await("the malformed record to hold its offset", Duration.ofSeconds(10), () -> committed(2) == 1);
		sleep(11_000); // longer than ten one-second attempts, so a recovering handler would advance
		assertThat(committed(2)).isEqualTo(1);
		assertThat(seatState(7300, 73002)).isNull();
	}

	@Test
	void rejectsAPayloadWhoseEventIdDoesNotMatchTheKey() {
		publish(9, "7450", order(7450, 100, 74500, OrderStateChanged.Status.PENDING, List.of(74501L),
				Instant.now().plusSeconds(600)));
		await("the marker before the identity mismatch", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7450, 74501)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(9) == 1);

		publish(9, "7450", order(7451, 200, 74501, OrderStateChanged.Status.PENDING, List.of(74502L),
				Instant.now().plusSeconds(600)));
		publish(9, "7450", order(7450, 300, 74502, OrderStateChanged.Status.PENDING, List.of(74502L),
				Instant.now().plusSeconds(600)));

		await("the identity mismatch to hold its offset", Duration.ofSeconds(10), () -> committed(9) == 1);
		sleep(2000);
		assertThat(committed(9)).isEqualTo(1);
		assertThat(seatState(7450, 74502)).isNull();
	}

	@Test
	void rejectsAKeyThatIsNotAnEventIdWithoutAdvancing() {
		publish(3, "7400", order(7400, 100, 74000, OrderStateChanged.Status.PENDING, List.of(74001L),
				Instant.now().plusSeconds(600)));
		await("the marker before the invalid key", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7400, 74001)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(3) == 1);

		publish(3, "not-a-number", order(7400, 200, 74001, OrderStateChanged.Status.PENDING, List.of(74002L),
				Instant.now().plusSeconds(600)));
		publish(3, "7400", order(7400, 300, 74002, OrderStateChanged.Status.PENDING, List.of(74002L),
				Instant.now().plusSeconds(600)));

		await("the invalid key to hold its offset", Duration.ofSeconds(10), () -> committed(3) == 1);
		sleep(2000);
		assertThat(committed(3)).isEqualTo(1);
		assertThat(seatState(7400, 74002)).isNull();
	}

	@Test
	void rejectsAFractionalOrderIdWithoutAdvancing() {
		publish(10, "7460", order(7460, 100, 74600, OrderStateChanged.Status.PENDING, List.of(74601L),
				Instant.now().plusSeconds(600)));
		await("the marker before the fractional Order id", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7460, 74601)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(10) == 1);

		String fractional = order(7460, 200, 74601, OrderStateChanged.Status.PENDING, List.of(74602L),
				Instant.now().plusSeconds(600)).replace("\"orderId\":74601", "\"orderId\":74601.5");
		assertThat(fractional).contains("\"orderId\":74601.5");
		publish(10, "7460", fractional);
		publish(10, "7460", order(7460, 300, 74602, OrderStateChanged.Status.PENDING, List.of(74602L),
				Instant.now().plusSeconds(600)));

		await("the fractional Order id to hold its offset", Duration.ofSeconds(10), () -> committed(10) == 1);
		sleep(2000);
		assertThat(committed(10)).isEqualTo(1);
		assertThat(seatState(7460, 74602)).isNull();
	}

	@Test
	void rejectsAFractionalSeatIdInASnapshotWithoutAdvancing() {
		publish(11, "7470", EventSnapshot.toJson(snapshot(7470, 100, seat(74701, 1))));
		await("the marker snapshot", Duration.ofSeconds(30), () -> Long.valueOf(100L).equals(definitionVersion(7470)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(11) == 1);

		String fractional = EventSnapshot.toJson(snapshot(7470, 200, seat(74702, 2)))
			.replace("\"id\":74702", "\"id\":74702.5");
		assertThat(fractional).contains("\"id\":74702.5");
		publish(11, "7470", fractional);
		publish(11, "7470", EventSnapshot.toJson(snapshot(7470, 300, seat(74702, 2))));

		await("the fractional Seat id to hold its offset", Duration.ofSeconds(10), () -> committed(11) == 1);
		sleep(2000);
		assertThat(committed(11)).isEqualTo(1);
		assertThat(definitionVersion(7470)).isEqualTo(100L);
		assertThat(jdbc.sql("SELECT count(*) FROM event_seat WHERE event_id = 7470 AND seat_id = 74702")
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void rejectsAnExplicitNullOrUnknownTypeWithoutAdvancing() {
		publish(4, "7500", order(7500, 100, 75000, OrderStateChanged.Status.PENDING, List.of(75001L),
				Instant.now().plusSeconds(600)));
		publish(5, "7600", order(7600, 100, 76000, OrderStateChanged.Status.PENDING, List.of(76001L),
				Instant.now().plusSeconds(600)));
		await("the markers before the type failures", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7500, 75001)) && "PENDING".equals(seatState(7600, 76001)));
		await("the marker offsets", Duration.ofSeconds(10), () -> committed(4) == 1 && committed(5) == 1);

		publish(4, "7500", "{\"type\":null," + orderFields(7500, 200, 75001, List.of(75002L)) + "}");
		publish(4, "7500", order(7500, 300, 75002, OrderStateChanged.Status.PENDING, List.of(75002L),
				Instant.now().plusSeconds(600)));
		publish(5, "7600", "{\"type\":\"mystery\"," + orderFields(7600, 200, 76001, List.of(76002L)) + "}");
		publish(5, "7600", order(7600, 300, 76002, OrderStateChanged.Status.PENDING, List.of(76002L),
				Instant.now().plusSeconds(600)));

		await("the type failures to hold their offsets", Duration.ofSeconds(10),
				() -> committed(4) == 1 && committed(5) == 1);
		sleep(2000);
		assertThat(committed(4)).isEqualTo(1);
		assertThat(committed(5)).isEqualTo(1);
		assertThat(seatState(7500, 75002)).isNull();
		assertThat(seatState(7600, 76002)).isNull();
	}

	@Test
	void rejectsAPresentButNullPendingDeadlineWithoutAdvancing() {
		publish(6, "7700", order(7700, 100, 77000, OrderStateChanged.Status.PENDING, List.of(77001L),
				Instant.now().plusSeconds(600)));
		await("the marker before the null deadline", Duration.ofSeconds(30),
				() -> "PENDING".equals(seatState(7700, 77001)));
		await("the marker's offset", Duration.ofSeconds(10), () -> committed(6) == 1);

		String nullDeadline = order(7700, 200, 77001, OrderStateChanged.Status.PENDING, List.of(77002L),
				Instant.now().plusSeconds(600)).replaceFirst("\"claimedUntil\":\"[^\"]*\"", "\"claimedUntil\":null");
		assertThat(nullDeadline).contains("\"claimedUntil\":null");
		publish(6, "7700", nullDeadline);
		publish(6, "7700", order(7700, 300, 77002, OrderStateChanged.Status.PENDING, List.of(77002L),
				Instant.now().plusSeconds(600)));

		await("the null deadline to hold its offset", Duration.ofSeconds(10), () -> committed(6) == 1);
		sleep(2000);
		assertThat(committed(6)).isEqualTo(1);
		assertThat(seatState(7700, 77002)).isNull();
	}

	@Test
	void retriesAfterACommitBeforeAcknowledgementAndConvergesOnTheDuplicate() {
		FAIL_AFTER_COMMIT.set(true);
		publish(7, "7800", order(7800, 100, 78000, OrderStateChanged.Status.PENDING, List.of(78001L),
				Instant.now().plusSeconds(600)));

		await("the duplicate delivery to converge", Duration.ofSeconds(30),
				() -> FAILURES.get() == 1 && APPLICATIONS.get() >= 2 && committed(7) == 1);
		assertThat(seatVersion(7800, 78001)).isEqualTo(100L);
		assertThat(jdbc.sql("SELECT count(*) FROM order_projection WHERE event_id = 7800").query(Long.class).single())
			.isEqualTo(1);
		assertThat(jdbc.sql("SELECT count(*) FROM seat_projection WHERE event_id = 7800").query(Long.class).single())
			.isEqualTo(1);
	}

	@Test
	void consumesAOneHundredThousandSeatSnapshotThroughKafka() {
		List<EventSnapshot.Seat> seats = IntStream.rangeClosed(1, 100_000)
			.mapToObj(number -> new EventSnapshot.Seat(7_900_000L + number, 1, number))
			.toList();
		String payload = EventSnapshot.toJson(snapshot(7900, 1000, seats.toArray(EventSnapshot.Seat[]::new)));
		int bytes = payload.getBytes(StandardCharsets.UTF_8).length;
		assertThat(bytes).isGreaterThan(1024 * 1024).isLessThan(12 * 1024 * 1024);

		publish(8, "7900", payload);

		await("the full 100,000-Seat definition", Duration.ofSeconds(120), () -> jdbc.sql("""
				SELECT count(*) FROM event_seat WHERE event_id = 7900
				""").query(Long.class).single() == 100_000);
		assertThat(jdbc.sql("SELECT total_seats FROM event_definition WHERE event_id = 7900")
			.query(Integer.class)
			.single()).isEqualTo(100_000);
		assertThat(jdbc.sql("SELECT count(*) FROM event_zone WHERE event_id = 7900").query(Long.class).single())
			.isEqualTo(1);
	}

	@Test
	void configuresRecordAcknowledgementAndAFiniteFetchLimit() {
		var properties = consumers.getConfigurationProperties();
		assertThat(properties.get("enable.auto.commit").toString()).isEqualTo("false");
		assertThat(properties.get("auto.offset.reset").toString()).isEqualTo("earliest");
		assertThat(properties.get("group.id")).isEqualTo(GROUP);
		assertThat(properties.get("max.partition.fetch.bytes").toString()).isEqualTo("16777216");
		assertThat(properties.get("fetch.max.bytes").toString()).isEqualTo("16777216");
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class FailureConfiguration {

		@Bean
		@Primary
		OrderProjection failingOrderProjection(@Qualifier("orderProjection") OrderProjection delegate) {
			return change -> {
				delegate.apply(change);
				APPLICATIONS.incrementAndGet();
				if (FAIL_AFTER_COMMIT.compareAndSet(true, false)) {
					FAILURES.incrementAndGet();
					throw new IllegalStateException("simulated failure after the projection commit");
				}
			};
		}

	}

	private static EventSnapshot snapshot(long eventId, long version, EventSnapshot.Seat... seats) {
		return new EventSnapshot(eventId, version, "Rock 100% Live", "A concert", "Music", "Grand Hall", "Ha Noi",
				EVENT_START, EVENT_START.plusSeconds(7200), EventSnapshot.Status.ON_SALE, 2, 10, seats.length, false,
				List.of(new EventSnapshot.Zone(eventId, "General Admission", 0.0, List.of(seats))));
	}

	private static EventSnapshot.Seat seat(long id, int number) {
		return new EventSnapshot.Seat(id, 1, number);
	}

	private static String order(long eventId, long version, long orderId, OrderStateChanged.Status status,
			List<Long> seatIds, Instant claimedUntil) {
		return OrderStateChanged.toJson(new OrderStateChanged(eventId, version, orderId, 1, status, seatIds,
				EVENT_START, claimedUntil));
	}

	private static String orderFields(long eventId, long version, long orderId, List<Long> seatIds) {
		return "\"eventId\":%d,\"eventVersion\":%d,\"orderId\":%d,\"customerId\":1,\"status\":\"PENDING\","
			.formatted(eventId, version, orderId) + "\"seatIds\":[" + seatIds.getFirst()
			+ "],\"occurredAt\":\"2099-01-01T19:00:00Z\",\"claimedUntil\":\"2099-01-01T20:00:00Z\"";
	}

	private static String extra(String json) {
		return json.substring(0, json.length() - 1) + ",\"futureField\":{\"x\":1}}";
	}

	private static void publish(int partition, String key, String value) {
		try (KafkaProducer<String, String> producer = producer()) {
			producer.send(new ProducerRecord<>(TOPIC, partition, key, value)).get(20, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static KafkaProducer<String, String> producer() {
		return new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
				ProducerConfig.ACKS_CONFIG, "all", ProducerConfig.MAX_REQUEST_SIZE_CONFIG, 16 * 1024 * 1024,
				ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
				ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName()));
	}

	private static Admin admin() {
		return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
				AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG,
				10_000));
	}

	private long committed(int partition) {
		try (Admin admin = admin()) {
			var offsets = admin.listConsumerGroupOffsets(GROUP)
				.partitionsToOffsetAndMetadata()
				.get(10, TimeUnit.SECONDS);
			var offset = offsets.get(new org.apache.kafka.common.TopicPartition(TOPIC, partition));
			return offset == null ? -1 : offset.offset();
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private String seatState(long eventId, long seatId) {
		return jdbc.sql("SELECT state FROM seat_projection WHERE event_id = :event AND seat_id = :seat")
			.param("event", eventId)
			.param("seat", seatId)
			.query(String.class)
			.optional()
			.orElse(null);
	}

	private Long definitionVersion(long eventId) {
		return jdbc.sql("SELECT version FROM event_definition WHERE event_id = :event")
			.param("event", eventId)
			.query(Long.class)
			.optional()
			.orElse(null);
	}

	private Long seatVersion(long eventId, long seatId) {
		return jdbc.sql("SELECT version FROM seat_projection WHERE event_id = :event AND seat_id = :seat")
			.param("event", eventId)
			.param("seat", seatId)
			.query(Long.class)
			.optional()
			.orElse(null);
	}

	private Instant seatDeadline(long eventId, long seatId) {
		var values = jdbc.sql("SELECT claimed_until FROM seat_projection WHERE event_id = :event AND seat_id = :seat")
			.param("event", eventId)
			.param("seat", seatId)
			.query(java.time.OffsetDateTime.class)
			.list();
		return values.isEmpty() || values.getFirst() == null ? null : values.getFirst().toInstant();
	}

	private Instant orderDeadline(long eventId, long orderId) {
		var values = jdbc.sql("SELECT claimed_until FROM order_projection WHERE event_id = :event AND order_id = :order")
			.param("event", eventId)
			.param("order", orderId)
			.query(java.time.OffsetDateTime.class)
			.list();
		return values.isEmpty() || values.getFirst() == null ? null : values.getFirst().toInstant();
	}

	private String orderStatus(long eventId, long orderId) {
		return jdbc.sql("SELECT status FROM order_projection WHERE event_id = :event AND order_id = :order")
			.param("event", eventId)
			.param("order", orderId)
			.query(String.class)
			.single();
	}

	private SeatStatus status(long eventId, long seatId) {
		return catalogue.seatMap(eventId)
			.orElseThrow()
			.stream()
			.flatMap(zone -> zone.seats().stream())
			.filter(seat -> seat.id() == seatId)
			.findFirst()
			.orElseThrow()
			.status();
	}

	private static void await(String description, Duration timeout, BooleanSupplier condition) {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			sleep(100);
		}
		fail(description + " did not happen within " + timeout);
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

}
