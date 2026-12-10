package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class NewEventTest {

	private static final Instant START = Instant.parse("2099-01-01T19:00:00Z");

	@Test
	void endsAfterItStarts() {
		assertThat(newEvent(START.plusSeconds(1)).endsAt()).isEqualTo(START.plusSeconds(1));
	}

	@Test
	void rejectsAnEventThatEndsWhenOrBeforeItStarts() {
		assertThatThrownBy(() -> newEvent(START)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> newEvent(START.minusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
	}

	private static Events.NewEvent newEvent(Instant endsAt) {
		return new Events.NewEvent("Gala", null, null, "Hall", null, START, endsAt, 2, 10, false, 3);
	}
}
