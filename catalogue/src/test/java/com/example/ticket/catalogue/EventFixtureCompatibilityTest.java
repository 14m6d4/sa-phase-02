package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.catalogue.adapter.messaging.CatalogueListener;
import com.example.ticket.catalogue.domain.CatalogueReader;
import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.SeatStatus;

@SpringBootTest(properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false",
		"spring.kafka.listener.auto-startup=false" })
class EventFixtureCompatibilityTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	static {
		POSTGRES.start();
		try (var admin = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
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
	CatalogueListener listener;

	@Autowired
	CatalogueReader catalogue;

	@Autowired
	JdbcClient jdbc;

	@BeforeEach
	void clear() {
		jdbc.sql("TRUNCATE event_definition, event_zone, event_seat, seat_projection, order_projection").update();
	}

	@Test
	void consumesCommittedEventSnapshotFixturesAndIgnoresUnknownFields() {
		listener.onRecord(record("7", 0, "/event-snapshot/current.json"));

		var event = catalogue.event(7).orElseThrow();
		assertThat(event.name()).isEqualTo("Gala");
		assertThat(event.venue()).isEqualTo("Grand Hall");
		assertThat(event.city()).isEqualTo("Hanoi");
		assertThat(event.status()).isEqualTo(EventDefinition.Status.ON_SALE);
		assertThat(event.totalSeats()).isEqualTo(2);
		assertThat(catalogue.seatMap(7).orElseThrow()).singleElement().satisfies(zone -> {
			assertThat(zone.name()).isEqualTo("General Admission");
			assertThat(zone.seats()).extracting(seat -> seat.id()).containsExactly(101L, 102L);
			assertThat(zone.seats()).extracting(seat -> seat.status()).containsOnly(SeatStatus.AVAILABLE);
		});

		listener.onRecord(record("7", 1, "/event-snapshot/current-with-unknown-field.json"));

		long version = jdbc.sql("SELECT version FROM event_definition WHERE event_id = 7").query(Long.class).single();
		assertThat(version).isEqualTo(43L);
		assertThat(catalogue.seatMap(7).orElseThrow()).singleElement()
			.satisfies(zone -> assertThat(zone.seats()).extracting(seat -> seat.id()).containsExactly(101L, 102L));
	}

	@Test
	void consumesCommittedV1OrderFixturesAndIgnoresUnknownFields() {
		listener.onRecord(record("7", 0, "/order-state-changed/v1.json"));

		assertThat(orderRow(7, 1001)).isEqualTo(new OrderRow("PENDING", null, 42L));
		assertThat(seatRow(7, 11)).isEqualTo(new SeatRow("PENDING", 1001L, null, 42L));
		assertThat(seatRow(7, 12)).isEqualTo(new SeatRow("PENDING", 1001L, null, 42L));

		listener.onRecord(record("7", 1, "/order-state-changed/v1-with-unknown-field.json"));

		assertThat(orderRow(7, 1001)).isEqualTo(new OrderRow("PAID", null, 43L));
		assertThat(seatRow(7, 11)).isEqualTo(new SeatRow("SOLD", 1001L, null, 43L));
		assertThat(seatRow(7, 12)).isEqualTo(new SeatRow("SOLD", 1001L, null, 43L));
	}

	@Test
	void consumesCommittedV2OrderFixtureWithClaimedUntil() {
		listener.onRecord(record("7", 0, "/order-state-changed/v2.json"));

		var claimedUntil = Instant.parse("2026-11-24T10:10:30Z");
		assertThat(orderRow(7, 1001)).isEqualTo(new OrderRow("PENDING", claimedUntil, 42L));
		assertThat(seatRow(7, 11)).isEqualTo(new SeatRow("PENDING", 1001L, claimedUntil, 42L));
		assertThat(seatRow(7, 12)).isEqualTo(new SeatRow("PENDING", 1001L, claimedUntil, 42L));
	}

	private OrderRow orderRow(long eventId, long orderId) {
		return jdbc.sql("""
				SELECT status, claimed_until, version FROM order_projection
				WHERE event_id = :event AND order_id = :order
				""")
			.param("event", eventId)
			.param("order", orderId)
			.query((rs, n) -> new OrderRow(rs.getString("status"), instant(rs, "claimed_until"), rs.getLong("version")))
			.single();
	}

	private SeatRow seatRow(long eventId, long seatId) {
		return jdbc.sql("""
				SELECT state, order_id, claimed_until, version FROM seat_projection
				WHERE event_id = :event AND seat_id = :seat
				""")
			.param("event", eventId)
			.param("seat", seatId)
			.query((rs, n) -> new SeatRow(rs.getString("state"), rs.getObject("order_id", Long.class),
					instant(rs, "claimed_until"), rs.getLong("version")))
			.single();
	}

	private static ConsumerRecord<String, String> record(String key, long offset, String fixturePath) {
		return new ConsumerRecord<>("ticket.sales.events.v1", 0, offset, key, fixture(fixturePath));
	}

	private static String fixture(String path) {
		try (InputStream in = EventFixtureCompatibilityTest.class.getResourceAsStream(path)) {
			assertThat(in).as("fixture %s", path).isNotNull();
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

	private record OrderRow(String status, Instant claimedUntil, long version) {
	}

	private record SeatRow(String state, Long orderId, Instant claimedUntil, long version) {
	}
}
