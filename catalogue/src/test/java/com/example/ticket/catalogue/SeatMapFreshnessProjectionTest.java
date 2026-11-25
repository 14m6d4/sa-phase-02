package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.EventDefinition.Seat;
import com.example.ticket.catalogue.domain.EventDefinition.Status;
import com.example.ticket.catalogue.domain.EventDefinition.Zone;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderProjection;

class SeatMapFreshnessProjectionTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	private static final HttpClient HTTP = HttpClient.newHttpClient();

	private static final Instant START = Instant.parse("2099-01-01T19:00:00Z");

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

	private static EventDefinition definition(long eventId, long version, List<Zone> zones) {
		int seats = zones.stream().mapToInt(z -> z.seats().size()).sum();
		return new EventDefinition(eventId, version, "Event " + eventId, "Desc", "Music", "Hall", "Ha Noi", START,
				START.plusSeconds(7200), Status.ON_SALE, 4, 10, seats, false, zones);
	}

	private static HttpResponse<String> getSeats(int port, long eventId) throws Exception {
		return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/events/" + eventId
				+ "/seats")).GET().build(), HttpResponse.BodyHandlers.ofString());
	}

	@Nested
	@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
			properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false",
					"spring.kafka.listener.auto-startup=false" })
	class DisabledByDefault {

		@LocalServerPort
		int port;

		@Autowired
		JdbcClient jdbc;

		@Autowired
		EventProjection events;

		@Autowired
		OrderProjection orders;

		@BeforeEach
		void clear() {
			jdbc.sql("TRUNCATE event_definition, event_zone, event_seat, seat_projection, order_projection, projection_revision")
				.update();
		}

		@Test
		void omitsRevisionHeaderAndWritesNoRevisionRowsWhenDisabled() throws Exception {
			events.apply(definition(10, 1, List.of(new Zone(1, "Floor", 0.0, List.of(new Seat(100, 1, 1))))));
			orders.apply(new OrderChange(10, 2, 500, OrderChange.Status.PENDING, List.of(100L),
					START.plusSeconds(60)));

			assertThat(jdbc.sql("SELECT count(*) FROM projection_revision").query(Long.class).single()).isZero();
			var response = getSeats(port, 10);
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(response.headers().firstValue("X-Seat-Map-Revision")).isEmpty();
		}
	}

	@Nested
	@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
			properties = { "catalogue.freshness.enabled=true", "management.server.port=0",
					"management.tracing.export.otlp.enabled=false", "spring.kafka.listener.auto-startup=false" })
	class Enabled {

		@LocalServerPort
		int port;

		@Autowired
		JdbcClient jdbc;

		@Autowired
		EventProjection events;

		@Autowired
		OrderProjection orders;

		@BeforeEach
		void clear() {
			jdbc.sql("TRUNCATE event_definition, event_zone, event_seat, seat_projection, order_projection, projection_revision")
				.update();
		}

		@Test
		void recordsFirstSeatAffectingRevisionIgnoresDuplicatesAndEmptySeatsAndEmitsSnapshotHeader()
				throws Exception {
			events.apply(definition(20, 1, List.of(new Zone(1, "Floor", 0.0, List.of(new Seat(200, 1, 1))))));
			long defRevision = revision(20, 1);

			var pending = new OrderChange(20, 5, 700, OrderChange.Status.PENDING, List.of(200L),
					START.plusSeconds(600));
			orders.apply(pending);
			long firstRevision = revision(20, 5);
			assertThat(firstRevision).isGreaterThan(defRevision);

			// Duplicate delivery preserves the original revision and does not advance max(revision).
			orders.apply(pending);
			assertThat(revision(20, 5)).isEqualTo(firstRevision);
			assertThat(maxRevision(20)).isEqualTo(firstRevision);

			// Empty seatIds (already freed before expiry) writes no revision row.
			orders.apply(new OrderChange(20, 6, 700, OrderChange.Status.EXPIRED, List.of(), null));
			assertThat(jdbc.sql("SELECT count(*) FROM projection_revision WHERE event_id = 20 AND event_version = 6")
				.query(Long.class)
				.single()).isZero();
			assertThat(maxRevision(20)).isEqualTo(firstRevision);

			var response = getSeats(port, 20);
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(response.headers().firstValue("X-Seat-Map-Revision"))
				.contains(Long.toString(firstRevision));
			assertThat(response.body()).contains("\"status\":\"HELD\"");

			orders.apply(new OrderChange(20, 7, 700, OrderChange.Status.PAID, List.of(200L), null));
			long paidRevision = revision(20, 7);
			assertThat(paidRevision).isGreaterThan(firstRevision);

			var paidResponse = getSeats(port, 20);
			assertThat(paidResponse.statusCode()).isEqualTo(200);
			assertThat(paidResponse.headers().firstValue("X-Seat-Map-Revision"))
				.contains(Long.toString(paidRevision));
			assertThat(paidResponse.body()).contains("\"status\":\"SOLD\"");
		}

		@Test
		void emitsRevisionHeaderEvenForZeroZoneEvent() throws Exception {
			events.apply(definition(30, 1, List.of()));
			long rev = revision(30, 1);

			var response = getSeats(port, 30);
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(response.body()).isEqualTo("[]");
			assertThat(response.headers().firstValue("X-Seat-Map-Revision")).contains(Long.toString(rev));
		}

		private long revision(long eventId, long eventVersion) {
			return jdbc.sql("SELECT revision FROM projection_revision WHERE event_id = :e AND event_version = :v")
				.param("e", eventId)
				.param("v", eventVersion)
				.query(Long.class)
				.single();
		}

		private long maxRevision(long eventId) {
			return jdbc.sql("SELECT coalesce(max(revision), 0) FROM projection_revision WHERE event_id = :e")
				.param("e", eventId)
				.query(Long.class)
				.single();
		}
	}
}
