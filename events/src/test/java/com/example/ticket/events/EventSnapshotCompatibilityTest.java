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
class EventSnapshotCompatibilityTest {

	private static final EventSnapshot CURRENT = new EventSnapshot(7, 42, "Gala", "An evening of music", "Music",
		"Grand Hall", "Hanoi", Instant.parse("2026-11-24T19:00:00Z"), Instant.parse("2026-11-24T22:00:00Z"),
		EventSnapshot.Status.ON_SALE, 3, 10, 2, false,
		List.of(new EventSnapshot.Zone(7, "General Admission", 0.0,
			List.of(new EventSnapshot.Seat(101, 1, 1), new EventSnapshot.Seat(102, 1, 2)))));

	@Test
	void producerWritesTheCommittedSchema() {
		var mapper = JsonMapper.builder().build();
		assertThat(mapper.readTree(EventSnapshot.toJson(CURRENT))).isEqualTo(mapper.readTree(fixture("current.json")));
	}

	@Test
	void consumerReadsTheCommittedSchema() {
		assertThat(EventSnapshot.fromJson(fixture("current.json"))).isEqualTo(CURRENT);
	}

	@Test
	void consumerIgnoresFieldsALaterVersionAdds() {
		var event = EventSnapshot.fromJson(fixture("current-with-unknown-field.json"));

		assertThat(event.eventVersion()).isEqualTo(43);
		assertThat(event.zones().getFirst().seats()).extracting(EventSnapshot.Seat::id).containsExactly(101L, 102L);
	}

	@Test
	void partitionKeyIsTheEventId() {
		assertThat(CURRENT.partitionKey()).isEqualTo("7");
	}

	private static String fixture(String name) {
		try (InputStream in = EventSnapshotCompatibilityTest.class.getResourceAsStream("/event-snapshot/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
