package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
class PlaceOrderTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Holds holds;

	@Value("${sales.grace}")
	Duration grace;

	@Autowired
	javax.sql.DataSource dataSource;

	long event;
	long seatA;
	long seatB;

	@BeforeEach
	void seed() {
		event = newEvent("ON_SALE");
		seatA = newSeat(event, "A1");
		seatB = newSeat(event, "A2");
	}

	@Test
	void claimsAllSeatsInOneOrder() {
		var body = assertThat(order(1, event, seatA, seatB)).hasStatus(201).bodyJson();
		body.extractingPath("$.status").isEqualTo("PENDING");
		body.extractingPath("$.eventName").isEqualTo("Test");
		body.extractingPath("$.orderCode").asString().matches("TKR-\\d{8}-[0-9A-F]{6,}");
		body.extractingPath("$.totalAmount").isEqualTo(0.0);
		body.extractingPath("$.createdAt").isNotNull();
		body.extractingPath("$.items[*].id").asArray().containsExactly((int) seatA, (int) seatB);
		body.extractingPath("$.items[*].seatId").asArray().containsExactly((int) seatA, (int) seatB);
		body.extractingPath("$.items[*].zoneName").asArray().containsExactly("General Admission", "General Admission");
		body.extractingPath("$.items[*].rowLabel").asArray().containsExactly("A", "A");
		body.extractingPath("$.items[*].seatNumber").asArray().containsExactly(1, 2);
		body.extractingPath("$.items[*].unitPrice").asArray().containsExactly(0.0, 0.0);
		assertThat(claimedBy(seatA)).isNotNull().isEqualTo(claimedBy(seatB));
	}

	@Test
	void claimsTheSeatsUntilTheGraceEnds() {
		long placed = orderId(order(1, event, seatA));
		var expiresAt = jdbc.sql("SELECT expires_at FROM orders WHERE id = :o").param("o", placed)
			.query(OffsetDateTime.class).single().toInstant();
		assertThat(claimedUntil(seatA)).isEqualTo(expiresAt.plus(grace));
	}

	@Test
	void secondCustomerGetsConflictAndClaimsNothing() {
		assertThat(order(1, event, seatA)).hasStatus(201);
		assertThat(order(2, event, seatB, seatA)).hasStatus(409);
		assertThat(claimedBy(seatB)).isNull();
	}

	@Test
	void eventNotOnSaleIsConflict() {
		long upcoming = newEvent("UPCOMING");
		assertThat(order(1, upcoming, newSeat(upcoming, "B1"))).hasStatus(409);
	}

	@Test
	void doubleClickGetsConflictWithTheExistingOrderId() {
		long first = orderId(order(1, event, seatA));
		assertThat(order(1, event, seatB)).hasStatus(409)
			.bodyJson().extractingPath("$.orderId").isEqualTo((int) first);
		assertThat(claimedBy(seatB)).isNull();
	}

	@Test
	void doubleClickOverlappingPastTheLockTimeoutStillGetsTheExistingOrderId() throws Exception {
		try (var first = dataSource.getConnection()) {
			// the first click's transaction holds the Pending slot past the second's lock_timeout (200 ms)
			first.setAutoCommit(false);
			var rs = first.createStatement().executeQuery("""
					INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
					VALUES (1, %d, 'PENDING', 1, now() + interval '10 minutes') RETURNING id""".formatted(event));
			rs.next();
			long firstId = rs.getLong(1);
			var second = java.util.concurrent.CompletableFuture.supplyAsync(() -> order(1, event, seatB).exchange());
			Thread.sleep(300);
			first.commit();
			assertThat(second.get(5, java.util.concurrent.TimeUnit.SECONDS)).hasStatus(409)
				.bodyJson().extractingPath("$.orderId").isEqualTo((int) firstId);
		}
		assertThat(claimedBy(seatB)).isNull();
	}

	@Test
	void lapsedPendingOrderStillBlocksDuringGrace() {
		long first = orderId(order(1, event, seatA));
		holds.lapse(first, Duration.ofSeconds(1));
		assertThat(order(1, event, seatB)).hasStatus(409)
			.bodyJson().extractingPath("$.orderId").isEqualTo((int) first);
	}

	@Test
	void ownPendingOrderPastGraceIsExpiredByTheNextOrder() {
		long first = orderId(order(1, event, seatA));
		holds.lapse(first, Duration.ofHours(1));
		assertThat(order(1, event, seatA, seatB)).hasStatus(201);
		assertThat(statusOf(first)).isEqualTo("EXPIRED");
	}

	@Test
	void seatCapCountsPaidSeatsAndTheNewOrder() {
		jdbc.sql("""
				INSERT INTO orders (customer_id, event_id, status, seat_count, expires_at)
				VALUES (1, :e, 'PAID', 3, now())""").param("e", event).update();
		long seatC = newSeat(event, "A3");
		assertThat(order(1, event, seatA, seatB)).hasStatus(409);
		assertThat(claimedBy(seatA)).isNull();
		assertThat(order(1, event, seatC)).hasStatus(201);
	}

	@Test
	void seatLockedByAnotherOrderInFlightIsConflictWithoutWaiting() throws Exception {
		try (var other = dataSource.getConnection()) {
			other.setAutoCommit(false);
			other.createStatement().execute("SELECT 1 FROM seats WHERE id = " + seatA + " FOR UPDATE");
			long start = System.nanoTime();
			assertThat(order(1, event, seatB, seatA)).hasStatus(409);
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
			other.rollback();
		}
		assertThat(claimedBy(seatB)).isNull();
	}

	@Test
	void lockHeldPastTheLockTimeoutIsConflict() throws Exception {
		long first = orderId(order(1, event, seatA));
		holds.lapse(first, Duration.ofHours(1));
		try (var sweeper = dataSource.getConnection()) {
			sweeper.setAutoCommit(false);
			sweeper.createStatement().execute("SELECT 1 FROM orders WHERE id = " + first + " FOR UPDATE");
			long start = System.nanoTime();
			assertThat(order(1, event, seatB)).hasStatus(409);
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
			sweeper.rollback();
		}
	}

	@Test
	void placedOrderWritesItsOutboxRowInTheSameTransaction() {
		long placed = orderId(order(1, event, seatB, seatA));
		assertThat(order(2, event, seatA)).hasStatus(409);
		assertThat(outbox()).singleElement().satisfies(change -> {
			assertThat(change.orderId()).isEqualTo(placed);
			assertThat(change.eventId()).isEqualTo(event);
			assertThat(change.customerId()).isEqualTo(1);
			assertThat(change.status()).isEqualTo(OrderStateChanged.Status.PENDING);
			assertThat(change.seatIds()).containsExactlyInAnyOrder(seatA, seatB);
			assertThat(change.claimedUntil()).isEqualTo(claimedUntil(seatA));
		});
	}

	@Test
	void expiringTheLapsedOrderWritesItsOutboxRow() {
		long first = orderId(order(1, event, seatA));
		holds.lapse(first, Duration.ofHours(1));
		long second = orderId(order(1, event, seatB));
		assertThat(outbox()).extracting(OrderStateChanged::orderId, OrderStateChanged::status, OrderStateChanged::seatIds)
			.containsExactly(
				org.assertj.core.groups.Tuple.tuple(first, OrderStateChanged.Status.PENDING, java.util.List.of(seatA)),
				org.assertj.core.groups.Tuple.tuple(first, OrderStateChanged.Status.EXPIRED, java.util.List.of(seatA)),
				org.assertj.core.groups.Tuple.tuple(second, OrderStateChanged.Status.PENDING, java.util.List.of(seatB)));
		assertThat(outbox().get(1).claimedUntil()).isNull();
	}

	@Test
	void customerReadsTheirOwnOrder() {
		long placed = orderId(order(1, event, seatA));
		var body = assertThat(read(1, placed)).hasStatus(200).bodyJson();
		body.extractingPath("$.status").isEqualTo("PENDING");
		body.extractingPath("$.totalAmount").isEqualTo(0.0);
		body.extractingPath("$.items[*].id").asArray().containsExactly((int) seatA);
		body.extractingPath("$.items[*].seatId").asArray().containsExactly((int) seatA);
		body.extractingPath("$.items[*].zoneName").asArray().containsExactly("General Admission");
		body.extractingPath("$.items[*].rowLabel").asArray().containsExactly("A");
		body.extractingPath("$.items[*].seatNumber").asArray().containsExactly(1);
		body.extractingPath("$.items[*].unitPrice").asArray().containsExactly(0.0);
		assertThat(read(2, placed)).hasStatus(404);
	}

	@Test
	void numericSeatLabelsMapToRowOneOnCreateAndRead() {
		long numericSeat = newSeat(event, "5");
		var createdResult = order(1, event, numericSeat).exchange();
		var created = assertThat(createdResult).hasStatus(201).bodyJson();
		created.extractingPath("$.totalAmount").isEqualTo(0.0);
		created.extractingPath("$.items[0].id").isEqualTo((int) numericSeat);
		created.extractingPath("$.items[0].seatId").isEqualTo((int) numericSeat);
		created.extractingPath("$.items[0].zoneName").isEqualTo("General Admission");
		created.extractingPath("$.items[0].rowLabel").isEqualTo("1");
		created.extractingPath("$.items[0].seatNumber").isEqualTo(5);
		created.extractingPath("$.items[0].unitPrice").isEqualTo(0.0);

		long id = Long.parseLong(com.jayway.jsonpath.JsonPath.read(
				new String(createdResult.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8),
				"$.id").toString());
		var readBody = assertThat(read(1, id)).hasStatus(200).bodyJson();
		readBody.extractingPath("$.items[0].rowLabel").isEqualTo("1");
		readBody.extractingPath("$.items[0].seatNumber").isEqualTo(5);
	}

	@Test
	void lapsedOrderReadsAsExpiredDuringGraceWithoutAWrite() {
		long placed = orderId(order(1, event, seatA));
		holds.lapse(placed, Duration.ofSeconds(1));
		assertThat(read(1, placed)).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("EXPIRED");
		assertThat(statusOf(placed)).isEqualTo("PENDING");
		assertThat(claimedBy(seatA)).isEqualTo(placed);
	}

	@Test
	void unknownEventIsNotFound() {
		var result = order(1, Long.MAX_VALUE, seatA).exchange();
		assertThat(result).hasStatus(404).bodyJson().extractingPath("$.detail").isEqualTo("no such event");
		assertThat(new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8))
			.doesNotContain(Long.toString(Long.MAX_VALUE)).doesNotContain("Exception");
	}

	@Test
	void unknownOrderErrorBodyDoesNotLeakInternalIdsOrStackTraces() {
		var missing = read(1, 999999L).exchange();
		assertThat(missing).hasStatus(404).bodyJson().extractingPath("$.detail").isEqualTo("no such order");
		assertThat(new String(missing.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8))
			.doesNotContain("Order not found with id").doesNotContain("Exception");
	}

	@Test
	void unknownSeatIsNotFoundAndClaimsNothing() {
		assertThat(order(1, event, seatA, Long.MAX_VALUE)).hasStatus(404);
		assertThat(claimedBy(seatA)).isNull();
	}

	@Test
	void seatOfAnotherEventIsNotFound() {
		long other = newEvent("ON_SALE");
		assertThat(order(1, event, newSeat(other, "B1"))).hasStatus(404);
	}

	@Test
	void duplicateSeatIsBadRequest() {
		assertThat(order(1, event, seatA, seatA)).hasStatus(400);
	}

	private MockMvcTester.MockMvcRequestBuilder order(long customer, long eventId, long... seats) {
		var ids = java.util.Arrays.stream(seats).mapToObj(Long::toString).toList();
		return mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.access(customer))
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"eventId\":%d,\"seatIds\":[%s]}".formatted(eventId, String.join(",", ids)));
	}

	private MockMvcTester.MockMvcRequestBuilder read(long customer, long orderId) {
		return mvc.get().uri("/api/v1/orders/" + orderId).header("Authorization", "Bearer " + TestTokens.access(customer));
	}

	private long orderId(MockMvcTester.MockMvcRequestBuilder request) {
		var result = request.exchange();
		assertThat(result).hasStatus(201);
		return Long.parseLong(com.jayway.jsonpath.JsonPath.read(new String(result.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8), "$.id").toString());
	}

	private Instant claimedUntil(long seatId) {
		return jdbc.sql("SELECT claimed_until FROM seats WHERE id = :s").param("s", seatId)
			.query(OffsetDateTime.class).single().toInstant();
	}

	private String statusOf(long orderId) {
		return jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", orderId).query(String.class).single();
	}

	/** The relay's view: this Event's outbox rows in publishing order. */
	private java.util.List<OrderStateChanged> outbox() {
		return jdbc.sql("SELECT payload FROM outbox WHERE event_id = :e ORDER BY id").param("e", event)
			.query(String.class).list().stream().map(OrderStateChanged::fromJson).toList();
	}

	private long newEvent(String status) {
		return jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Test', :status, now() + interval '1 day', 4) RETURNING id""")
			.param("status", status).query(Long.class).single();
	}

	private long newSeat(long eventId, String label) {
		return jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, :l) RETURNING id")
			.param("e", eventId).param("l", label).query(Long.class).single();
	}

	private Long claimedBy(long seat) {
		return jdbc.sql("SELECT order_id FROM seats WHERE id = :s").param("s", seat)
			.query((rs, n) -> rs.getObject(1, Long.class)).list().getFirst();
	}
}
