package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.example.ticket.catalogue.domain.CatalogueReader;
import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.EventDefinition.Status;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderProjection;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {
				"management.server.port=0",
				"management.tracing.export.otlp.enabled=false",
				"spring.kafka.listener.auto-startup=false"
		})
class CatalogueHttpTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static final HttpClient HTTP = HttpClient.newHttpClient();

	private static final Instant FIRST = Instant.parse("2026-05-01T10:00:00Z");

	private static final Instant SECOND = Instant.parse("2026-05-02T10:00:00Z");

	private static final Instant THIRD = Instant.parse("2026-05-03T10:00:00Z");

	static {
		POSTGRES.start();
		try (var admin = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); var statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
		}
		catch (java.sql.SQLException e) {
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
	int port;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	EventProjection events;

	@Autowired
	OrderProjection orders;

	@Autowired
	CatalogueReader catalogue;

	@BeforeEach
	void clear() {
		jdbc.sql("TRUNCATE event_definition, event_zone, event_seat, seat_projection, order_projection").update();
	}

	@Test
	void servesTheDefaultPageInStableOrderWithoutInternalFields() throws Exception {
		seedCatalogue();

		var response = get("/api/v1/events");

		assertThat(response.statusCode()).isEqualTo(200);
		var page = JSON.readTree(response.body());
		assertThat(page.propertyNames()).containsExactlyInAnyOrder("content", "totalElements", "totalPages", "size",
				"number");
		assertThat(page.get("totalElements").asLong()).isEqualTo(4);
		assertThat(page.get("totalPages").asInt()).isEqualTo(1);
		assertThat(page.get("size").asInt()).isEqualTo(12);
		assertThat(page.get("number").asInt()).isZero();
		assertThat(ids(page.get("content"))).containsExactly(20L, 40L, 10L, 30L);
		assertThat(page.get("content").values())
			.allSatisfy(event -> assertThat(event.propertyNames()).containsExactlyInAnyOrder("id", "name",
					"description", "category", "venue", "city", "startsAt", "endsAt", "status", "maxSeatsPerUser",
					"holdDurationMinutes", "totalSeats", "gated"));
		assertThat(page.get("content").values().stream().filter(event -> event.get("id").asLong() == 30))
			.singleElement()
			.satisfies(event -> assertThat(event.get("status").asString()).isEqualTo("CANCELLED"));
	}

	@Test
	void filtersLiterallyAndCaseInsensitively() throws Exception {
		seedCatalogue();

		assertThat(ids(JSON.readTree(get("/api/v1/events?search=rock").body()).get("content")))
			.containsExactly(20L, 40L, 10L);
		assertThat(ids(JSON.readTree(get("/api/v1/events?search=" + encode("100%")).body()).get("content")))
			.containsExactly(20L);
		assertThat(ids(JSON.readTree(get("/api/v1/events?city=" + encode("HA NOI")).body()).get("content")))
			.containsExactly(20L, 40L, 10L);
		assertThat(ids(JSON.readTree(get("/api/v1/events?startsAfter=2026-05-01T10:00:00Z").body())
			.get("content"))).containsExactly(10L, 30L);
		assertThat(ids(JSON.readTree(get("/api/v1/events?startsBefore=2026-05-03T10:00:00Z").body())
			.get("content"))).containsExactly(20L, 40L, 10L);
		assertThat(ids(JSON.readTree(
				get("/api/v1/events?startsAfter=2026-05-01T10:00:00Z&startsBefore=2026-05-03T10:00:00Z").body())
			.get("content"))).containsExactly(10L);
	}

	@Test
	void pagesWithTheRequestedSizeAndRejectsInvalidPageParameters() throws Exception {
		seedCatalogue();

		var secondPage = JSON.readTree(get("/api/v1/events?page=1&size=2").body());
		assertThat(ids(secondPage.get("content"))).containsExactly(10L, 30L);
		assertThat(secondPage.get("number").asInt()).isEqualTo(1);
		assertThat(secondPage.get("size").asInt()).isEqualTo(2);
		assertThat(secondPage.get("totalElements").asLong()).isEqualTo(4);
		assertThat(secondPage.get("totalPages").asInt()).isEqualTo(2);

		assertThat(ids(JSON.readTree(get("/api/v1/events?page=2&size=2").body()).get("content"))).isEmpty();

		assertThat(get("/api/v1/events?page=-1").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?size=-1").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?size=0").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?size=101").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?size=10000").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?size=100000").statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/events?startsAfter=not-a-date").statusCode()).isEqualTo(400);

		var maxPage = get("/api/v1/events?size=100");
		assertThat(maxPage.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(maxPage.body()).get("size").asInt()).isEqualTo(100);
	}

	@Test
	void servesOneEventAndUnknownEventsAreNotFound() throws Exception {
		seedCatalogue();

		var response = get("/api/v1/events/30");

		assertThat(response.statusCode()).isEqualTo(200);
		var event = JSON.readTree(response.body());
		assertThat(event.propertyNames()).containsExactlyInAnyOrder("id", "name", "description", "category", "venue",
				"city", "startsAt", "endsAt", "status", "maxSeatsPerUser", "holdDurationMinutes", "totalSeats",
				"gated");
		assertThat(event.get("id").asLong()).isEqualTo(30);
		assertThat(event.get("status").asString()).isEqualTo("CANCELLED");
		assertThat(event.get("startsAt").asString()).isEqualTo("2026-05-03T10:00:00Z");

		var missingEvent = get("/api/v1/events/999");
		assertThat(missingEvent.statusCode()).isEqualTo(404);
		assertThat(JSON.readTree(missingEvent.body()).get("detail").asString()).isEqualTo("no such event");
		assertThat(missingEvent.body()).doesNotContain("No event 999").doesNotContain("Exception");

		var missingSeats = get("/api/v1/events/999/seats");
		assertThat(missingSeats.statusCode()).isEqualTo(404);
		assertThat(JSON.readTree(missingSeats.body()).get("detail").asString()).isEqualTo("no such event");
		assertThat(missingSeats.body()).doesNotContain("No event 999").doesNotContain("Exception");

		var badId = get("/api/v1/events/not-a-number");
		assertThat(badId.statusCode()).isEqualTo(400);
		assertThat(badId.body()).doesNotContain("NumberFormatException").doesNotContain("MethodArgumentTypeMismatch");
	}

	@Test
	void servesZonesAndSeatsInDeterministicOrderWithDatabaseClockStatuses() throws Exception {
		seedCatalogue();
		claim(20, 11, true);
		claim(20, 12, false);
		sell(20, 13);

		var response = get("/api/v1/events/20/seats");

		assertThat(response.statusCode()).isEqualTo(200);
		var zones = JSON.readTree(response.body());
		assertThat(zones.values()).allSatisfy(zone -> assertThat(zone.propertyNames())
			.containsExactlyInAnyOrder("id", "name", "price", "seats"));
		assertThat(ids(zones)).containsExactly(1L, 2L);
		assertThat(zones.get(0).get("name").asString()).isEqualTo("Floor");
		assertThat(zones.get(1).get("name").asString()).isEqualTo("Balcony");
		var floorSeats = zones.get(0).get("seats");
		assertThat(ids(floorSeats)).containsExactly(11L, 12L, 13L);
		assertThat(statuses(floorSeats)).containsExactly("HELD", "AVAILABLE", "SOLD");
		assertThat(ids(zones.get(1).get("seats"))).containsExactly(21L);
		assertThat(statuses(zones.get(1).get("seats"))).containsExactly("AVAILABLE");
		assertThat(floorSeats.get(0).propertyNames()).containsExactlyInAnyOrder("id", "rowIndex", "seatNumber",
				"status");

		assertThat(jdbc.sql("""
				SELECT state = 'PENDING' AND claimed_until < statement_timestamp()
				FROM seat_projection WHERE event_id = 20 AND seat_id = 12
				""").query(Boolean.class).single()).isTrue();
	}

	@Test
	void servesALegacyPendingClaimWithoutADeadlineAsHeldUntilANewerChange() throws Exception {
		events.apply(event(70, 1, "Legacy", "Ha Noi", FIRST, Status.ON_SALE,
				List.of(zone(1, "Floor", 10.0, seat(71, 1, 1)))));
		jdbc.sql("""
				INSERT INTO seat_projection (event_id, seat_id, state, order_id, claimed_until, version)
				VALUES (70, 71, 'PENDING', 900, NULL, 10)
				""").update();

		assertThat(statuses(JSON.readTree(get("/api/v1/events/70/seats").body()).get(0).get("seats")))
			.containsExactly("HELD");

		orders.apply(new OrderChange(70, 11, 900, OrderChange.Status.EXPIRED, List.of(71L), null));

		assertThat(statuses(JSON.readTree(get("/api/v1/events/70/seats").body()).get(0).get("seats")))
			.containsExactly("AVAILABLE");
	}

	@Test
	void servesAnEmptySeatMapForAKnownEventWithoutZones() throws Exception {
		events.apply(event(60, 1, "No zones", "Ha Noi", FIRST, Status.UPCOMING, List.of()));

		var response = get("/api/v1/events/60/seats");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo("[]");
	}

	@Test
	void keepsAnOrderThatArrivedBeforeItsDefinition() throws Exception {
		orders.apply(new OrderChange(50, 100, 500, OrderChange.Status.PENDING, List.of(51L),
				Instant.now().plusSeconds(3600)));
		assertThat(get("/api/v1/events/50/seats").statusCode()).isEqualTo(404);

		events.apply(event(50, 1, "Late", "Ha Noi", FIRST, Status.ON_SALE,
				List.of(zone(1, "Floor", 10.0, seat(51, 1, 1)))));

		var response = get("/api/v1/events/50/seats");
		assertThat(response.statusCode()).isEqualTo(200);
		var seats = JSON.readTree(response.body()).get(0).get("seats");
		assertThat(statuses(seats)).containsExactly("HELD");
	}

	@Test
	void revalidatesTheSeatMapEtagIncludingItsTimeDerivedStatus() throws Exception {
		events.apply(event(20, 1, "Rock 100% Live", "ha noi", FIRST, Status.ON_SALE,
				List.of(zone(1, "Floor", 10.0, seat(11, 1, 1)))));
		claim(20, 11, false);

		var first = get("/api/v1/events/20/seats");
		assertThat(first.statusCode()).isEqualTo(200);
		var firstEtag = first.headers().firstValue("ETag").orElseThrow();
		assertThat(firstEtag).isEqualTo(etag(first.body()));
		assertThat(first.headers().firstValue("Cache-Control")).isEmpty();
		assertThat(statuses(JSON.readTree(first.body()).get(0).get("seats"))).containsExactly("AVAILABLE");

		var unchanged = get("/api/v1/events/20/seats", "If-None-Match", firstEtag);
		assertThat(unchanged.statusCode()).isEqualTo(304);
		assertThat(unchanged.body()).isEmpty();
		assertThat(unchanged.headers().firstValue("ETag")).contains(firstEtag);

		jdbc.sql("""
				UPDATE seat_projection SET claimed_until = statement_timestamp() + interval '1 hour'
				WHERE event_id = 20 AND seat_id = 11
				""").update();

		var changed = get("/api/v1/events/20/seats", "If-None-Match", firstEtag);
		assertThat(changed.statusCode()).isEqualTo(200);
		var changedEtag = changed.headers().firstValue("ETag").orElseThrow();
		assertThat(changedEtag).isNotEqualTo(firstEtag);
		assertThat(statuses(JSON.readTree(changed.body()).get(0).get("seats"))).containsExactly("HELD");

		var revalidated = get("/api/v1/events/20/seats", "If-None-Match", changedEtag);
		assertThat(revalidated.statusCode()).isEqualTo(304);
		assertThat(revalidated.body()).isEmpty();
		assertThat(revalidated.headers().firstValue("ETag")).contains(changedEtag);
	}

	private void seedCatalogue() {
		events.apply(event(30, 1, "Jazz Night", "Da Nang", THIRD, Status.CANCELLED, List.of()));
		events.apply(event(10, 1, "Spring Rock", "Ha Noi", SECOND, Status.ON_SALE,
				List.of(zone(1, "Floor", 10.0, seat(11, 1, 1)))));
		events.apply(event(20, 2, "Rock 100% Live", "ha noi", FIRST, Status.ON_SALE,
				List.of(zone(2, "Balcony", 20.0, seat(21, 2, 1)),
						zone(1, "Floor", 10.0, seat(13, 2, 1), seat(12, 1, 2), seat(11, 1, 1)))));
		events.apply(event(40, 1, "Rock 100X Live", "ha noi", FIRST, Status.ON_SALE, List.of()));
	}

	private static EventDefinition event(long eventId, long version, String name, String city, Instant startsAt,
			Status status, List<EventDefinition.Zone> zones) {
		return new EventDefinition(eventId, version, name, name + " description", "Music", "Venue", city, startsAt,
				startsAt.plusSeconds(7200), status, 4, 10, 1000, false, zones);
	}

	private static EventDefinition.Zone zone(long id, String name, double price, EventDefinition.Seat... seats) {
		return new EventDefinition.Zone(id, name, price, List.of(seats));
	}

	private static EventDefinition.Seat seat(long id, int rowIndex, int seatNumber) {
		return new EventDefinition.Seat(id, rowIndex, seatNumber);
	}

	private void claim(long eventId, long seatId, boolean active) {
		jdbc.sql("""
				INSERT INTO seat_projection (event_id, seat_id, state, order_id, claimed_until, version)
				VALUES (:event, :seat, 'PENDING', 900,
				        statement_timestamp() + (:offset) * interval '1 hour', 1)
				""")
			.param("event", eventId)
			.param("seat", seatId)
			.param("offset", active ? 1 : -1)
			.update();
	}

	private void sell(long eventId, long seatId) {
		jdbc.sql("""
				INSERT INTO seat_projection (event_id, seat_id, state, order_id, claimed_until, version)
				VALUES (:event, :seat, 'SOLD', 901, NULL, 1)
				""").param("event", eventId).param("seat", seatId).update();
	}

	private HttpResponse<String> get(String path) throws Exception {
		return get(path, "", "");
	}

	private HttpResponse<String> get(String path, String header, String value) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + this.port + path)).GET();
		if (!header.isEmpty()) {
			builder.header(header, value);
		}
		return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static String etag(String body) throws Exception {
		var digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
		return "\"" + HexFormat.of().formatHex(digest) + "\"";
	}

	private static List<Long> ids(JsonNode array) {
		return array.values().stream().map(node -> node.get("id").asLong()).toList();
	}

	private static List<String> statuses(JsonNode array) {
		return array.values().stream().map(node -> node.get("status").asString()).toList();
	}

}
