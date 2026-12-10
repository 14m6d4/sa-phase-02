package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AdminEventTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Events events;

	@Autowired
	DataSource dataSource;

	@Test
	void customerCannotUseTheAdminApi() {
		assertThat(mvc.get().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.access(1)))
			.hasStatus(403);
		assertThat(mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.access(1))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(2))).hasStatus(403);
		assertThat(mvc.patch().uri("/api/v1/admin/events/1").header("Authorization", "Bearer " + TestTokens.access(1))
			.contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"CANCELLED\"}")).hasStatus(403);
	}

	@Test
	void adminEventListPagesWithBoundedSizeAndAllowsMissingSearch() {
		long first = create(2);
		long second = create(2);
		assertThat(status(second, "ON_SALE")).hasStatus(200);

		assertThat(mvc.get().uri("/api/v1/admin/events")).hasStatus(401);

		var defaultPage = mvc.get().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9));
		assertThat(defaultPage).hasStatus(200).bodyJson().satisfies(body -> {
			assertThat(body).extractingPath("$.size").isEqualTo(12);
			assertThat(body).extractingPath("$.number").isEqualTo(0);
			assertThat(body).extractingPath("$.totalElements").asNumber().satisfies(n -> assertThat(n.longValue()).isGreaterThanOrEqualTo(2));
		});

		var filtered = mvc.get().uri("/api/v1/admin/events?search=gala&status=ON_SALE&page=0&size=1")
			.header("Authorization", "Bearer " + TestTokens.admin(9));
		assertThat(filtered).hasStatus(200).bodyJson().satisfies(body -> {
			assertThat(body).extractingPath("$.size").isEqualTo(1);
			assertThat(body).extractingPath("$.content.length()").isEqualTo(1);
		});

		var emptySearch = mvc.get().uri("/api/v1/admin/events?search=")
			.header("Authorization", "Bearer " + TestTokens.admin(9));
		assertThat(emptySearch).hasStatus(200).bodyJson().extractingPath("$.totalElements").asNumber()
			.satisfies(n -> assertThat(n.longValue()).isGreaterThanOrEqualTo(2));

		var endedFilter = mvc.get().uri("/api/v1/admin/events?status=ENDED")
			.header("Authorization", "Bearer " + TestTokens.admin(9));
		assertThat(endedFilter).hasStatus(200).bodyJson().satisfies(body -> {
			assertThat(body).extractingPath("$.content").asArray().isEmpty();
			assertThat(body).extractingPath("$.totalElements").isEqualTo(0);
		});
		assertThat(mvc.get().uri("/api/v1/admin/events?status=ENDED&size=101")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?status=BOGUS")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);

		var maxPage = mvc.get().uri("/api/v1/admin/events?size=100")
			.header("Authorization", "Bearer " + TestTokens.admin(9));
		assertThat(maxPage).hasStatus(200).bodyJson().extractingPath("$.size").isEqualTo(100);

		assertThat(mvc.get().uri("/api/v1/admin/events?page=-1")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?size=-1")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?size=0")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?size=101")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?size=10000")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);
		assertThat(mvc.get().uri("/api/v1/admin/events?size=100000")
			.header("Authorization", "Bearer " + TestTokens.admin(9))).hasStatus(400);

		assertThat(first).isNotEqualTo(second);
	}

	@Test
	void createdEventIsUpcomingWithItsSeatsAndTakesOrdersOnceTheSaleOpens() {
		long event = create(3);
		List<Long> seats = seatsOf(event);
		assertThat(seats).hasSize(3);
		assertThat(order(1, event, seats.getFirst())).hasStatus(409);

		var body = assertThat(status(event, "ON_SALE")).hasStatus(200).bodyJson();
		body.extractingPath("$.status").isEqualTo("ON_SALE");
		body.extractingPath("$.totalSeats").isEqualTo(3);
		assertThat(order(1, event, seats.getFirst())).hasStatus(201);
	}

	@Test
	void createdEventStoresItsBrowseMetadataAndPublishesItsSnapshot() {
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"name":"Snapshot Gala","description":"An evening of music","category":"Music","venue":"Grand Hall",
					 "city":"Hanoi","startsAt":"2099-01-01T19:00:00Z","endsAt":"2099-01-01T22:00:00Z","totalSeats":3}
					""")
			.exchange();
		var body = assertThat(result).hasStatus(201).bodyJson();
		body.extractingPath("$.name").isEqualTo("Snapshot Gala");
		body.extractingPath("$.description").isEqualTo("An evening of music");
		body.extractingPath("$.category").isEqualTo("Music");
		body.extractingPath("$.venue").isEqualTo("Grand Hall");
		body.extractingPath("$.city").isEqualTo("Hanoi");
		body.extractingPath("$.status").isEqualTo("UPCOMING");
		long event = id(result);
		var response = new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
		assertThat(Instant.parse(com.jayway.jsonpath.JsonPath.read(response, "$.endsAt")))
			.isEqualTo(Instant.parse("2099-01-01T22:00:00Z"));

		var stored = jdbc.sql("""
				SELECT description, category, venue, city, ends_at FROM events WHERE id = :event
				""").param("event", event)
			.query((rs, n) -> new StoredMetadata(rs.getString("description"), rs.getString("category"),
					rs.getString("venue"), rs.getString("city"), rs.getObject("ends_at", OffsetDateTime.class).toInstant()))
			.single();
		assertThat(stored.description()).isEqualTo("An evening of music");
		assertThat(stored.category()).isEqualTo("Music");
		assertThat(stored.venue()).isEqualTo("Grand Hall");
		assertThat(stored.city()).isEqualTo("Hanoi");
		assertThat(stored.endsAt()).isEqualTo(Instant.parse("2099-01-01T22:00:00Z"));

		var rows = snapshotsOf(event);
		assertThat(rows).hasSize(1);
		var snapshot = EventSnapshot.fromJson(rows.getFirst().payload());
		assertThat(snapshot.type()).isEqualTo("event-snapshot");
		assertThat(rows.getFirst().id()).isEqualTo(snapshot.eventVersion());
		assertThat(snapshot.eventId()).isEqualTo(event);
		assertThat(snapshot.name()).isEqualTo("Snapshot Gala");
		assertThat(snapshot.description()).isEqualTo("An evening of music");
		assertThat(snapshot.category()).isEqualTo("Music");
		assertThat(snapshot.venue()).isEqualTo("Grand Hall");
		assertThat(snapshot.city()).isEqualTo("Hanoi");
		assertThat(snapshot.status()).isEqualTo(EventSnapshot.Status.UPCOMING);
		assertThat(snapshot.maxSeatsPerUser()).isEqualTo(2);
		assertThat(snapshot.holdDurationMinutes()).isEqualTo(10);
		assertThat(snapshot.totalSeats()).isEqualTo(3);
		assertThat(snapshot.gated()).isFalse();
		assertThat(snapshot.zones()).singleElement().satisfies(zone -> {
			assertThat(zone.id()).isEqualTo(event);
			assertThat(zone.name()).isEqualTo("General Admission");
			assertThat(zone.price()).isZero();
			assertThat(zone.seats()).extracting(EventSnapshot.Seat::id).containsExactlyElementsOf(seatsOf(event));
			assertThat(zone.seats()).extracting(EventSnapshot.Seat::rowIndex).containsOnly(1);
			assertThat(zone.seats()).extracting(EventSnapshot.Seat::seatNumber).containsExactly(1, 2, 3);
		});
	}

	@Test
	void statusChangesPublishANewerSnapshotOnlyWhenTheStatusChanges() {
		long event = create(2);
		var created = snapshotsOf(event);
		assertThat(created).hasSize(1);

		assertThat(status(event, "ON_SALE")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("ON_SALE");
		var opened = snapshotsOf(event);
		assertThat(opened).hasSize(2);
		assertThat(opened.getLast().id()).isGreaterThan(created.getFirst().id());
		var openedSnapshot = EventSnapshot.fromJson(opened.getLast().payload());
		assertThat(openedSnapshot.eventVersion()).isEqualTo(opened.getLast().id());
		assertThat(openedSnapshot.status()).isEqualTo(EventSnapshot.Status.ON_SALE);
		assertThat(openedSnapshot.zones()).isEqualTo(EventSnapshot.fromJson(created.getFirst().payload()).zones());
		assertThat(openedSnapshot.name()).isEqualTo("Gala");
		assertThat(openedSnapshot.venue()).isEqualTo("Hall");

		assertThat(status(event, "ON_SALE")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("ON_SALE");
		assertThat(snapshotsOf(event)).hasSize(2);

		assertThat(status(event, "UPCOMING")).hasStatus(400);
		assertThat(snapshotsOf(event)).hasSize(2);

		assertThat(status(event, "CANCELLED")).hasStatus(200);
		var cancelled = snapshotsOf(event);
		assertThat(cancelled).hasSize(3);
		assertThat(EventSnapshot.fromJson(cancelled.getLast().payload()).status())
			.isEqualTo(EventSnapshot.Status.CANCELLED);

		assertThat(status(Long.MAX_VALUE, "ON_SALE")).hasStatus(404);
		assertThat(snapshotsOf(event)).hasSize(3);
	}

	@Test
	void legacyEventWithoutCompleteBrowseMetadataKeepsWorkingWithoutASnapshot() {
		long legacy = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap, hold_minutes)
				VALUES ('Legacy Gala', 'UPCOMING', now() + interval '1 day', 2, 10) RETURNING id
				""").query(Long.class).single();
		long partial = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap, hold_minutes, venue)
				VALUES ('Legacy Partial', 'UPCOMING', now() + interval '1 day', 2, 10, 'Old Hall') RETURNING id
				""").query(Long.class).single();

		var legacyBody = assertThat(status(legacy, "ON_SALE")).hasStatus(200).bodyJson();
		legacyBody.extractingPath("$.status").isEqualTo("ON_SALE");
		legacyBody.extractingPath("$.venue").isNull();
		legacyBody.extractingPath("$.endsAt").isNull();
		assertThat(snapshotsOf(legacy)).isEmpty();

		var partialBody = assertThat(status(partial, "CANCELLED")).hasStatus(200).bodyJson();
		partialBody.extractingPath("$.status").isEqualTo("CANCELLED");
		partialBody.extractingPath("$.venue").isEqualTo("Old Hall");
		partialBody.extractingPath("$.endsAt").isNull();
		assertThat(snapshotsOf(partial)).isEmpty();
	}

	@Test
	void failedSnapshotInsertRollsBackAnEventCreation() {
		long eventsBefore = count("events");
		long seatsBefore = count("seats");
		try {
			failSnapshotInserts();
			assertThatThrownBy(() -> events.create(new Events.NewEvent("Rollback Gala", null, null, "Hall", null,
					Instant.parse("2099-01-01T19:00:00Z"), Instant.parse("2099-01-01T22:00:00Z"), 2, 10, false, 2)))
				.isInstanceOf(DataAccessException.class);
		}
		finally {
			allowSnapshotInserts();
		}

		assertThat(count("events")).isEqualTo(eventsBefore);
		assertThat(count("seats")).isEqualTo(seatsBefore);
	}

	@Test
	void failedSnapshotInsertRollsBackAStatusChange() {
		long event = create(2);
		int snapshotsBefore = snapshotsOf(event).size();
		try {
			failSnapshotInserts();
			assertThatThrownBy(() -> events.changeStatus(event, EventStatus.ON_SALE))
				.isInstanceOf(DataAccessException.class);
		}
		finally {
			allowSnapshotInserts();
		}

		assertThat(jdbc.sql("SELECT status FROM events WHERE id = :event").param("event", event).query(String.class)
			.single()).isEqualTo("UPCOMING");
		assertThat(snapshotsOf(event)).hasSize(snapshotsBefore);
		assertThat(status(event, "ON_SALE")).hasStatus(200);
		assertThat(snapshotsOf(event)).hasSize(snapshotsBefore + 1);
	}

	@Test
	void cancellingTheEventCancelsItsPendingOrdersWithinOneSweeperPeriod() {
		long event = create(2);
		assertThat(status(event, "ON_SALE")).hasStatus(200);
		long seat = seatsOf(event).getFirst();
		assertThat(order(1, event, seat)).hasStatus(201);

		assertThat(status(event, "CANCELLED")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("CANCELLED");
		assertThat(order(2, event, seatsOf(event).getLast())).hasStatus(409);

		await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
			assertThat(jdbc.sql("SELECT status FROM orders WHERE event_id = :e").param("e", event).query(String.class).list())
				.containsExactly("CANCELLED");
			assertThat(jdbc.sql("SELECT order_id FROM seats WHERE id = :s").param("s", seat)
				.query((rs, n) -> rs.getObject(1, Long.class)).list()).containsOnlyNulls();
		});
		assertThat(jdbc.sql("""
				SELECT payload FROM outbox
				WHERE event_id = :e AND payload NOT LIKE '%event-snapshot%'
				ORDER BY id
				""").param("e", event).query(String.class).list().stream().map(OrderStateChanged::fromJson)
			.map(OrderStateChanged::status))
			.containsExactly(OrderStateChanged.Status.PENDING, OrderStateChanged.Status.CANCELLED);
	}

	@Test
	void orderHoldsItsSeatsForTheHoldDurationOfItsEvent() {
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"name":"Gala","venue":"Hall","startsAt":"2099-01-01T19:00:00Z","endsAt":"2099-01-01T22:00:00Z",
					 "totalSeats":1,"holdDurationMinutes":3}
					""")
			.exchange();
		assertThat(result).hasStatus(201).bodyJson().extractingPath("$.holdDurationMinutes").isEqualTo(3);
		long event = id(result);
		assertThat(status(event, "ON_SALE")).hasStatus(200);
		var placed = order(1, event, seatsOf(event).getFirst()).exchange();
		var body = new String(placed.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
		var created = Instant.parse(com.jayway.jsonpath.JsonPath.read(body, "$.createdAt"));
		var expires = Instant.parse(com.jayway.jsonpath.JsonPath.read(body, "$.expiresAt"));
		assertThat(Duration.between(created, expires)).isEqualTo(Duration.ofMinutes(3));
	}

	/** #23: a status change gives up on the Event row lock after 200 ms and answers 409 busy, as an Order does. */
	@Test
	void statusChangeOnALockedEventIsBusy() throws Exception {
		long event = create(1);
		try (var holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			holder.createStatement().execute("SELECT * FROM events WHERE id = %d FOR UPDATE".formatted(event));

			assertThat(status(event, "ON_SALE")).hasStatus(409).bodyJson().extractingPath("$.detail")
				.isEqualTo("busy, try again");

			holder.rollback();
		}
	}

	@Test
	void cancelledEventCannotOpenItsSale() {
		long event = create(1);
		assertThat(status(event, "CANCELLED")).hasStatus(200);
		assertThat(status(event, "ON_SALE")).hasStatus(400);
	}

	@Test
	void unknownEventIsNotFound() {
		var missing = status(Long.MAX_VALUE, "ON_SALE").exchange();
		assertThat(missing).hasStatus(404).bodyJson().extractingPath("$.detail").isEqualTo("no such event");
		assertThat(new String(missing.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8))
			.doesNotContain("Exception");
	}

	@Test
	void malformedJsonAndUnknownStatusInPatchReturnSanitizedBadRequest() {
		long event = create(1);

		var malformed = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content("{not-json").exchange();
		assertThat(malformed).hasStatus(400).bodyJson().extractingPath("$.detail").isEqualTo("invalid request");
		assertThat(new String(malformed.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8))
			.doesNotContain("Exception");

		var invalidStatus = status(event, "ENDED").exchange();
		assertThat(invalidStatus).hasStatus(400).bodyJson().extractingPath("$.detail").isEqualTo("invalid request");
		assertThat(new String(invalidStatus.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8))
			.doesNotContain("Exception");
	}

	@Test
	void eventWithoutSeatsIsBadRequest() {
		assertThat(mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(0))).hasStatus(400);
	}

	@Test
	void createRejectsMissingOrInvalidBrowseMetadata() {
		assertThat(adminCreate("""
				{"name":"No Venue","startsAt":"2099-01-01T19:00:00Z","endsAt":"2099-01-01T22:00:00Z","totalSeats":1}
				""")).hasStatus(400);
		assertThat(adminCreate("""
				{"name":"Blank Venue","venue":" ","startsAt":"2099-01-01T19:00:00Z",
				 "endsAt":"2099-01-01T22:00:00Z","totalSeats":1}
				""")).hasStatus(400);
		assertThat(adminCreate("""
				{"name":"No End","venue":"Hall","startsAt":"2099-01-01T19:00:00Z","totalSeats":1}
				""")).hasStatus(400);
		assertThat(adminCreate("""
				{"name":"Ends With Start","venue":"Hall","startsAt":"2099-01-01T19:00:00Z",
				 "endsAt":"2099-01-01T19:00:00Z","totalSeats":1}
				""")).hasStatus(400);
	}

	private MockMvcTester.MockMvcRequestBuilder adminCreate(String body) {
		return mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content(body);
	}

	private long create(int seats) {
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(seats)).exchange();
		var body = assertThat(result).hasStatus(201).bodyJson();
		body.extractingPath("$.status").isEqualTo("UPCOMING");
		body.extractingPath("$.venue").isEqualTo("Hall");
		body.extractingPath("$.maxSeatsPerUser").isEqualTo(2);
		body.extractingPath("$.holdDurationMinutes").isEqualTo(10);
		return id(result);
	}

	private static long id(MvcTestResult result) {
		var body = new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
		return Long.parseLong(com.jayway.jsonpath.JsonPath.read(body, "$.id").toString());
	}

	private static String newEvent(int seats) {
		return """
				{"name":"Gala","venue":"Hall","startsAt":"2099-01-01T19:00:00Z","endsAt":"2099-01-01T22:00:00Z","totalSeats":%d}"""
			.formatted(seats);
	}

	private MockMvcTester.MockMvcRequestBuilder status(long event, String status) {
		return mvc.patch().uri("/api/v1/admin/events/" + event).header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"%s\"}".formatted(status));
	}

	private MockMvcTester.MockMvcRequestBuilder order(long customer, long event, long seat) {
		return mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.access(customer))
			.contentType(MediaType.APPLICATION_JSON).content("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(event, seat));
	}

	/** The Seats the admin API generated; the Seat Map would show them through catalogue. */
	private List<Long> seatsOf(long event) {
		return jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id").param("e", event).query(Long.class).list();
	}

	private List<OutboxSnapshot> snapshotsOf(long event) {
		return jdbc.sql("""
				SELECT id, payload FROM outbox
				WHERE event_id = :event AND payload LIKE '%event-snapshot%'
				ORDER BY id
				""")
			.param("event", event)
			.query((rs, n) -> new OutboxSnapshot(rs.getLong("id"), rs.getString("payload")))
			.list();
	}

	private long count(String table) {
		return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
	}

	private void failSnapshotInserts() {
		jdbc.sql("""
				CREATE OR REPLACE FUNCTION outbox_fail_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
				    IF NEW.payload LIKE '%event-snapshot%' THEN
				        RAISE EXCEPTION 'snapshot insert failed';
				    END IF;
				    RETURN NEW;
				END $$;
				""").update();
		jdbc.sql("""
				CREATE TRIGGER outbox_fail_snapshot BEFORE INSERT ON outbox
				FOR EACH ROW EXECUTE FUNCTION outbox_fail_snapshot()
				""").update();
	}

	private void allowSnapshotInserts() {
		jdbc.sql("DROP TRIGGER IF EXISTS outbox_fail_snapshot ON outbox").update();
		jdbc.sql("DROP FUNCTION IF EXISTS outbox_fail_snapshot()").update();
	}

	private record StoredMetadata(String description, String category, String venue, String city, Instant endsAt) {
	}

	private record OutboxSnapshot(long id, String payload) {
	}
}
