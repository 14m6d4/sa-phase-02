package com.example.ticket.sales.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JdbcEventsTest {

	@Test
	void rejectsASnapshotAboveTwelveMebibytesOfUtf8() {
		String atLimit = "x".repeat(12 * 1024 * 1024);

		assertThatCode(() -> JdbcEvents.requireWithinLimit(atLimit)).doesNotThrowAnyException();
		assertThatThrownBy(() -> JdbcEvents.requireWithinLimit(atLimit + "x"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("12 MiB");
	}
}
