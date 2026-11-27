package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PayOrder;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxSchemaCompatibilityTest {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	@Autowired
	Events events;

	@Autowired
	Orders orders;

	@Autowired
	PayOrder payOrder;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	CircuitBreaker breaker;

	@BeforeEach
	void resetProvider() {
		FakeProvider.reset();
		breaker.reset();
	}

	@Test
	void committedFixturesMatchProducedSerializationAndPartitionKeys() {
		var orderFixture = JSON.readTree(fixture("/order-state-changed/v2.json"));
		var expectedOrder = new OrderStateChanged(7, 42, 1001, 5, OrderStateChanged.Status.PENDING, List.of(11L, 12L),
				Instant.parse("2026-11-24T10:00:00Z"), Instant.parse("2026-11-24T10:10:30Z"));
		assertThat(JSON.readTree(OrderStateChanged.toJson(expectedOrder))).isEqualTo(orderFixture);
		assertThat(expectedOrder.partitionKey()).isEqualTo("7");

		var snapshotFixture = JSON.readTree(fixture("/event-snapshot/current.json"));
		var expectedSnapshot = new EventSnapshot(7, 42, "Gala", "An evening of music", "Music", "Grand Hall", "Hanoi",
				Instant.parse("2026-11-24T19:00:00Z"), Instant.parse("2026-11-24T22:00:00Z"),
				EventSnapshot.Status.ON_SALE, 3, 10, 2, false,
				List.of(new EventSnapshot.Zone(7, "General Admission", 0.0,
						List.of(new EventSnapshot.Seat(101, 1, 1), new EventSnapshot.Seat(102, 1, 2)))));
		assertThat(JSON.readTree(EventSnapshot.toJson(expectedSnapshot))).isEqualTo(snapshotFixture);
		assertThat(expectedSnapshot.partitionKey()).isEqualTo("7");
	}

	@Test
	void salesOutboxPayloadsConformToCommittedFixtures() {
		var created = events.create(new Events.NewEvent("Compatibility Gala", "Live concert", "Music", "Grand Hall",
				"Hanoi", Instant.parse("2099-01-01T19:00:00Z"), Instant.parse("2099-01-01T22:00:00Z"), 2, 10, false,
				2));
		events.changeStatus(created.id(), EventStatus.ON_SALE);
		List<Long> seatIds = jdbc.sql("SELECT id FROM sales.seats WHERE event_id = :e ORDER BY id")
			.param("e", created.id())
			.query(Long.class)
			.list();

		var order1 = orders.place(1L, created.id(), List.of(seatIds.get(0)), false);
		payOrder.pay(1L, order1.id());
		var order2 = orders.place(2L, created.id(), List.of(seatIds.get(1)), false);
		orders.cancel(2L, order2.id());

		List<OutboxRow> rows = jdbc.sql("SELECT id, event_id, payload FROM sales.outbox WHERE event_id = :e ORDER BY id")
			.param("e", created.id())
			.query((rs, n) -> new OutboxRow(rs.getLong("id"), rs.getLong("event_id"), rs.getString("payload")))
			.list();

		assertThat(rows).hasSize(6);

		JsonNode snapshotContract = JSON.readTree(fixture("/event-snapshot/current.json"));
		JsonNode orderContract = JSON.readTree(fixture("/order-state-changed/v2.json"));

		List<OutboxRow> snapshotRows = rows.stream()
			.filter(row -> JSON.readTree(row.payload()).has("type"))
			.toList();
		assertThat(snapshotRows).hasSize(2);
		for (OutboxRow row : snapshotRows) {
			JsonNode node = JSON.readTree(row.payload());
			assertSnapshotMatchesContract(node, snapshotContract);
			EventSnapshot parsed = EventSnapshot.fromJson(row.payload());
			assertThat(parsed.eventId()).isEqualTo(row.eventId());
			assertThat(parsed.eventVersion()).isEqualTo(row.id());
			assertThat(parsed.partitionKey()).isEqualTo(Long.toString(row.eventId()));
		}

		List<OutboxRow> orderRows = rows.stream()
			.filter(row -> !JSON.readTree(row.payload()).has("type"))
			.toList();
		assertThat(orderRows).hasSize(4);
		for (OutboxRow row : orderRows) {
			JsonNode node = JSON.readTree(row.payload());
			assertThat(node.propertyNames()).containsExactlyInAnyOrderElementsOf(orderContract.propertyNames());
			assertThat(node.get("eventId").isIntegralNumber()).isTrue();
			assertThat(node.get("eventVersion").isIntegralNumber()).isTrue();
			assertThat(node.get("orderId").isIntegralNumber()).isTrue();
			assertThat(node.get("customerId").isIntegralNumber()).isTrue();
			assertThat(node.get("status").isString()).isTrue();
			assertThat(node.get("seatIds").isArray()).isTrue();
			assertThat(node.get("occurredAt").isString()).isTrue();

			OrderStateChanged parsed = OrderStateChanged.fromJson(row.payload());
			assertThat(parsed.eventId()).isEqualTo(row.eventId());
			assertThat(parsed.eventVersion()).isEqualTo(row.id());
			assertThat(parsed.partitionKey()).isEqualTo(Long.toString(row.eventId()));
			if (parsed.status() == OrderStateChanged.Status.PENDING) {
				assertThat(node.get("claimedUntil").isString()).isTrue();
				assertThat(parsed.claimedUntil()).isNotNull();
			}
			else {
				assertThat(node.get("claimedUntil").isNull()).isTrue();
				assertThat(parsed.claimedUntil()).isNull();
			}
		}
	}

	private static void assertSnapshotMatchesContract(JsonNode actual, JsonNode contract) {
		assertThat(actual.propertyNames()).containsExactlyInAnyOrderElementsOf(contract.propertyNames());
		assertThat(actual.get("type").asString()).isEqualTo(EventSnapshot.TYPE);
		assertThat(actual.get("zones").isArray()).isTrue();
		JsonNode contractZone = contract.get("zones").get(0);
		JsonNode contractSeat = contractZone.get("seats").get(0);
		for (JsonNode zone : actual.get("zones").values()) {
			assertThat(zone.propertyNames()).containsExactlyInAnyOrderElementsOf(contractZone.propertyNames());
			assertThat(zone.get("seats").isArray()).isTrue();
			for (JsonNode seat : zone.get("seats").values()) {
				assertThat(seat.propertyNames()).containsExactlyInAnyOrderElementsOf(contractSeat.propertyNames());
			}
		}
	}

	private static String fixture(String path) {
		try (InputStream in = OutboxSchemaCompatibilityTest.class.getResourceAsStream(path)) {
			assertThat(in).as("fixture %s", path).isNotNull();
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private record OutboxRow(long id, long eventId, String payload) {
	}
}
