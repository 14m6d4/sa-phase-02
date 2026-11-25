package com.example.ticket.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

// The committed fixtures are the contract: a fixture is never edited, a new schema version adds one.
// ponytail: runs in the events module only; the producer side moves to sales with the outbox relay
// ("relay outbox events to kafka", #35), the consumer side to catalogue ("build seat map and event
// views from sales events", #36), both against these fixtures.
class OrderStateChangedCompatibilityTest {

	private static final OrderStateChanged V2 = new OrderStateChanged(7, 42, 1001, 5, OrderStateChanged.Status.PENDING,
		List.of(11L, 12L), Instant.parse("2026-11-24T10:00:00Z"), Instant.parse("2026-11-24T10:10:30Z"));

	@Test
	void producerWritesTheCommittedSchema() {
		var mapper = JsonMapper.builder().build();
		assertThat(mapper.readTree(OrderStateChanged.toJson(V2))).isEqualTo(mapper.readTree(fixture("v2.json")));
	}

	@Test
	void consumerReadsTheCommittedSchema() {
		assertThat(OrderStateChanged.fromJson(fixture("v2.json"))).isEqualTo(V2);
	}

	@Test
	void consumerReadsV1WithoutClaimedUntil() {
		assertThat(OrderStateChanged.fromJson(fixture("v1.json"))).isEqualTo(new OrderStateChanged(7, 42, 1001, 5,
			OrderStateChanged.Status.PENDING, List.of(11L, 12L), Instant.parse("2026-11-24T10:00:00Z"), null));
	}

	@Test
	void consumerIgnoresFieldsALaterVersionAdds() {
		var event = OrderStateChanged.fromJson(fixture("v1-with-unknown-field.json"));

		assertThat(event.eventVersion()).isEqualTo(43);
		assertThat(event.status()).isEqualTo(OrderStateChanged.Status.PAID);
	}

	@Test
	void partitionKeyIsTheEventId() {
		assertThat(OrderStateChanged.fromJson(fixture("v1.json")).partitionKey()).isEqualTo("7");
	}

	private static String fixture(String name) {
		try (InputStream in = OrderStateChangedCompatibilityTest.class.getResourceAsStream("/order-state-changed/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
