package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EventQueryTest {

	@Test
	void acceptsValidPageAndBoundedSize() {
		var min = new Events.EventQuery(null, null, 0, 1);
		assertThat(min.page()).isZero();
		assertThat(min.size()).isEqualTo(1);

		var max = new Events.EventQuery("gala", EventStatus.ON_SALE, 3, Events.EventQuery.MAX_PAGE_SIZE);
		assertThat(max.size()).isEqualTo(100);
	}

	@Test
	void rejectsNegativePageAndOutOfRangeSize() {
		assertThatThrownBy(() -> new Events.EventQuery(null, null, -1, 12))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Events.EventQuery(null, null, 0, 0))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Events.EventQuery(null, null, 0, -5))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Events.EventQuery(null, null, 0, Events.EventQuery.MAX_PAGE_SIZE + 1))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Events.EventQuery(null, null, 0, 100_000))
			.isInstanceOf(IllegalArgumentException.class);
	}
}
