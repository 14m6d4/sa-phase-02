package com.example.ticket.waitingroom.adapter.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.waitingroom.domain.SaleStage;

class KafkaGatedEventsTest {

	private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

	private final KafkaGatedEvents events = new KafkaGatedEvents(Clock.fixed(NOW, ZoneOffset.UTC));

	@Test
	void upcomingGatedEventIsBeforeItsSaleAndOnSaleOneIsOpen() {
		record(snapshot(1, 1, EventSnapshot.Status.UPCOMING, true, NOW.plus(Duration.ofDays(1))));
		record(snapshot(2, 2, EventSnapshot.Status.ON_SALE, true, NOW.plus(Duration.ofDays(1))));
		assertThat(events.stage(1)).contains(SaleStage.BEFORE_SALE);
		assertThat(events.stage(2)).contains(SaleStage.ON_SALE);
		assertThat(events.onSale()).containsExactly(2L);
	}

	@Test
	void notGatedStartedCancelledOrUnknownEventHasNoWaitingRoom() {
		record(snapshot(1, 1, EventSnapshot.Status.ON_SALE, false, NOW.plus(Duration.ofDays(1))));
		record(snapshot(2, 2, EventSnapshot.Status.ON_SALE, true, NOW.minusSeconds(1)));
		record(snapshot(3, 3, EventSnapshot.Status.CANCELLED, true, NOW.plus(Duration.ofDays(1))));
		assertThat(events.stage(1)).isEmpty();
		assertThat(events.stage(2)).isEmpty();
		assertThat(events.stage(3)).isEmpty();
		assertThat(events.stage(4)).isEmpty();
		assertThat(events.onSale()).isEmpty();
	}

	@Test
	void theLatestVersionWinsWhateverTheOrder() {
		record(snapshot(1, 5, EventSnapshot.Status.ON_SALE, true, NOW.plus(Duration.ofDays(1))));
		record(snapshot(1, 3, EventSnapshot.Status.UPCOMING, true, NOW.plus(Duration.ofDays(1))));
		assertThat(events.stage(1)).contains(SaleStage.ON_SALE);
		record(snapshot(1, 9, EventSnapshot.Status.CANCELLED, true, NOW.plus(Duration.ofDays(1))));
		assertThat(events.stage(1)).isEmpty();
	}

	@Test
	void orderRecordsAndUnreadableRecordsAreSkipped() {
		var change = new OrderStateChanged(1, 2, 3, 4, OrderStateChanged.Status.PENDING, List.of(5L), NOW, NOW);
		events.onRecord(new ConsumerRecord<>("t", 0, 0, "1", OrderStateChanged.toJson(change)));
		events.onRecord(new ConsumerRecord<>("t", 0, 1, "1", "{not json"));
		events.onRecord(new ConsumerRecord<>("t", 0, 2, "1", null));
		events.onRecord(new ConsumerRecord<>("t", 0, 3, "1", "{\"type\":\"event-snapshot\",\"eventId\":1}"));
		assertThat(events.stage(1)).isEmpty();
	}

	private void record(EventSnapshot snapshot) {
		events.onRecord(new ConsumerRecord<>("t", 0, snapshot.eventVersion(), snapshot.partitionKey(),
				EventSnapshot.toJson(snapshot)));
	}

	private static EventSnapshot snapshot(long id, long version, EventSnapshot.Status status, boolean gated,
			Instant startsAt) {
		return new EventSnapshot(id, version, "E" + id, null, null, "Arena", null, startsAt, startsAt.plusSeconds(3600),
				status, 4, 10, 0, gated, List.of());
	}
}
