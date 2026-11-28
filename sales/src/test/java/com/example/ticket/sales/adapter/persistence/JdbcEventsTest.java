package com.example.ticket.sales.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.sales.TestcontainersConfiguration;
import com.example.ticket.sales.domain.Event;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.Events.NewEvent;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JdbcEventsTest {

	@Autowired
	Events events;

	@Autowired
	JdbcClient jdbc;

	@Test
	void snapshotParsesNonNumericSeatLabelsLikeOrderItems() {
		Instant startsAt = Instant.parse("2099-02-01T19:00:00Z");
		Event created = events.create(new NewEvent("Labels", "Desc", "Music", "Hall", "Ha Noi", startsAt,
				startsAt.plusSeconds(7200), 4, 10, false, 4));
		List<Long> seatIds = jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id")
			.param("e", created.id())
			.query(Long.class)
			.list();
		jdbc.sql("UPDATE seats SET label = 'A1' WHERE id = :id").param("id", seatIds.get(0)).update();
		jdbc.sql("UPDATE seats SET label = 'VIP' WHERE id = :id").param("id", seatIds.get(1)).update();
		jdbc.sql("UPDATE seats SET label = 'A0' WHERE id = :id").param("id", seatIds.get(2)).update();
		jdbc.sql("UPDATE seats SET label = '5' WHERE id = :id").param("id", seatIds.get(3)).update();

		events.changeStatus(created.id(), EventStatus.ON_SALE);

		String payload = jdbc.sql("SELECT payload FROM outbox WHERE event_id = :e ORDER BY id DESC LIMIT 1")
			.param("e", created.id())
			.query(String.class)
			.single();
		EventSnapshot snapshot = EventSnapshot.fromJson(payload);
		assertThat(snapshot.zones()).singleElement().satisfies(zone -> assertThat(zone.seats()).containsExactly(
				new EventSnapshot.Seat(seatIds.get(0), 1, 1),
				new EventSnapshot.Seat(seatIds.get(1), 1, 2),
				new EventSnapshot.Seat(seatIds.get(2), 1, 3),
				new EventSnapshot.Seat(seatIds.get(3), 1, 5)));
	}
}
