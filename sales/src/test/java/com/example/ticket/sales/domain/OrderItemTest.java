package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class OrderItemTest {

	@Test
	void parsesNumericSeatLabelsInRowOne() {
		assertThat(Order.Item.fromSeat(10L, "5"))
			.isEqualTo(new Order.Item(10L, 10L, "General Admission", "1", 5, 0.0));
	}

	@Test
	void splitsAlphanumericLabelsIntoRowAndSeatNumber() {
		assertThat(Order.Item.fromSeat(11L, "A1"))
			.isEqualTo(new Order.Item(11L, 11L, "General Admission", "A", 1, 0.0));
		assertThat(Order.Item.fromSeat(12L, "VIP12"))
			.isEqualTo(new Order.Item(12L, 12L, "General Admission", "VIP", 12, 0.0));
	}

	@Test
	void handlesLabelsWithoutTrailingDigitsOrOverflowSafely() {
		assertThat(Order.Item.fromSeat(13L, "VIP"))
			.isEqualTo(new Order.Item(13L, 13L, "General Admission", "VIP", 0, 0.0));
		assertThat(Order.Item.fromSeat(14L, "A99999999999999999999"))
			.isEqualTo(new Order.Item(14L, 14L, "General Admission", "A", 0, 0.0));
		assertThat(Order.Item.fromSeat(15L, null))
			.isEqualTo(new Order.Item(15L, 15L, "General Admission", "", 0, 0.0));
	}

	@Test
	void sumsItemPricesIntoTotalAmount() {
		var items = List.of(
			new Order.Item(1L, 1L, "VIP", "A", 1, 150.0),
			new Order.Item(2L, 2L, "VIP", "A", 2, 150.0));
		var order = new Order(100L, 1L, 2L, "Test", OrderStatus.PENDING, items,
			Instant.parse("2026-11-26T10:10:00Z"), Instant.parse("2026-11-26T10:00:00Z"), null);

		assertThat(order.totalAmount()).isEqualTo(300.0);
		assertThat(order.seatIds()).containsExactly(1L, 2L);
	}
}
