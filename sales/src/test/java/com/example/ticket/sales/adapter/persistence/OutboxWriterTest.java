package com.example.ticket.sales.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.TestcontainersConfiguration;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxWriterTest {

	@Autowired
	OutboxWriter outbox;

	@Autowired
	JdbcClient jdbc;

	@Test
	void payloadVersionMatchesDrawnOutboxRowId() {
		long eventId = 900_001L;
		var drawnOrderVersion = new AtomicLong();
		outbox.publish(eventId, version -> {
			drawnOrderVersion.set(version);
			return OrderStateChanged.toJson(new OrderStateChanged(eventId, version, 12L, 34L,
					OrderStateChanged.Status.PENDING, List.of(56L), Instant.parse("2026-11-28T10:00:00Z"),
					Instant.parse("2026-11-28T10:10:00Z")));
		});

		var orderRow = jdbc.sql("SELECT id, payload FROM outbox WHERE id = :id")
			.param("id", drawnOrderVersion.get())
			.query((rs, n) -> new Row(rs.getLong("id"), rs.getString("payload")))
			.single();
		assertThat(orderRow.id()).isEqualTo(drawnOrderVersion.get());
		assertThat(OrderStateChanged.fromJson(orderRow.payload()).eventVersion()).isEqualTo(orderRow.id());

		var drawnSnapshotVersion = new AtomicLong();
		outbox.publish(eventId, version -> {
			drawnSnapshotVersion.set(version);
			return EventSnapshot.toJson(new EventSnapshot(eventId, version, "Outbox Check", null, null, "Hall", null,
					Instant.parse("2026-12-01T19:00:00Z"), Instant.parse("2026-12-01T21:00:00Z"),
					EventSnapshot.Status.UPCOMING, 4, 10, 1, false, List.of()));
		});

		var snapshotRow = jdbc.sql("SELECT id, payload FROM outbox WHERE id = :id")
			.param("id", drawnSnapshotVersion.get())
			.query((rs, n) -> new Row(rs.getLong("id"), rs.getString("payload")))
			.single();
		assertThat(snapshotRow.id()).isEqualTo(drawnSnapshotVersion.get());
		assertThat(EventSnapshot.fromJson(snapshotRow.payload()).eventVersion()).isEqualTo(snapshotRow.id());
	}

	@Test
	void rejectsAnyOutboxPayloadAboveTwelveMebibytesOfUtf8() {
		String atLimit = "x".repeat(OutboxWriter.MAX_PAYLOAD_BYTES);
		assertThatCode(() -> OutboxWriter.requireWithinLimit(atLimit)).doesNotThrowAnyException();
		assertThatThrownBy(() -> OutboxWriter.requireWithinLimit(atLimit + "x"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("12 MiB");

		long eventId = 900_002L;
		assertThatThrownBy(() -> outbox.publish(eventId, version -> atLimit + "x"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("12 MiB");
		assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_id = :e").param("e", eventId).query(Integer.class).single())
			.isZero();
	}

	private record Row(long id, String payload) {
	}
}
