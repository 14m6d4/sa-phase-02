package com.example.ticket.catalogue.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class EventSearchTest {

	@Test
	void enforcesPageAndSizeBounds() {
		var valid = new EventSearch(null, null, null, null, 0, EventSearch.MAX_PAGE_SIZE);
		assertThat(valid.size()).isEqualTo(100);

		assertThatThrownBy(() -> new EventSearch(null, null, null, null, -1, 12))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EventSearch(null, null, null, null, 0, 0))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EventSearch(null, null, null, null, 0, -5))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EventSearch(null, null, null, null, 0, EventSearch.MAX_PAGE_SIZE + 1))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EventSearch(null, null, null, null, 0, 10_000))
			.isInstanceOf(IllegalArgumentException.class);
	}
}
