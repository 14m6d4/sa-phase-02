package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.example.ticket.events.OrderStateChanged;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AdminEventTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Test
	void customerCannotUseTheAdminApi() {
		assertThat(mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.valid(1))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(2))).hasStatus(403);
		assertThat(mvc.patch().uri("/api/v1/admin/events/1").header("Authorization", "Bearer " + TestTokens.valid(1))
			.contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"CANCELLED\"}")).hasStatus(403);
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
		assertThat(jdbc.sql("SELECT payload FROM outbox WHERE event_id = :e ORDER BY id").param("e", event).query(String.class)
			.list().stream().map(OrderStateChanged::fromJson).map(OrderStateChanged::status))
			.containsExactly(OrderStateChanged.Status.PENDING, OrderStateChanged.Status.CANCELLED);
	}

	@Test
	void orderHoldsItsSeatsForTheHoldDurationOfItsEvent() {
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"name\":\"Gala\",\"startsAt\":\"2099-01-01T19:00:00Z\",\"totalSeats\":1,\"holdDurationMinutes\":3}")
			.exchange();
		assertThat(result).hasStatus(201).bodyJson().extractingPath("$.holdDurationMinutes").isEqualTo(3);
		long event = Long.parseLong(com.jayway.jsonpath.JsonPath.read(
				new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8), "$.id").toString());
		assertThat(status(event, "ON_SALE")).hasStatus(200);
		var placed = order(1, event, seatsOf(event).getFirst()).exchange();
		var body = new String(placed.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
		var created = java.time.Instant.parse(com.jayway.jsonpath.JsonPath.read(body, "$.createdAt"));
		var expires = java.time.Instant.parse(com.jayway.jsonpath.JsonPath.read(body, "$.expiresAt"));
		assertThat(Duration.between(created, expires)).isEqualTo(Duration.ofMinutes(3));
	}

	@Test
	void cancelledEventCannotOpenItsSale() {
		long event = create(1);
		assertThat(status(event, "CANCELLED")).hasStatus(200);
		assertThat(status(event, "ON_SALE")).hasStatus(400);
	}

	@Test
	void unknownEventIsNotFound() {
		assertThat(status(Long.MAX_VALUE, "ON_SALE")).hasStatus(404);
	}

	@Test
	void eventWithoutSeatsIsBadRequest() {
		assertThat(mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(0))).hasStatus(400);
	}

	private long create(int seats) {
		var result = mvc.post().uri("/api/v1/admin/events").header("Authorization", "Bearer " + TestTokens.admin(9))
			.contentType(MediaType.APPLICATION_JSON).content(newEvent(seats)).exchange();
		var body = assertThat(result).hasStatus(201).bodyJson();
		body.extractingPath("$.status").isEqualTo("UPCOMING");
		body.extractingPath("$.maxSeatsPerUser").isEqualTo(4);
		body.extractingPath("$.holdDurationMinutes").isEqualTo(10);
		return Long.parseLong(com.jayway.jsonpath.JsonPath.read(new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8), "$.id").toString());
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
		return mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.valid(customer))
			.contentType(MediaType.APPLICATION_JSON).content("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(event, seat));
	}

	/** The Seats the admin API generated; the Seat Map would show them through catalogue. */
	private List<Long> seatsOf(long event) {
		return jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id").param("e", event).query(Long.class).list();
	}
}
