package com.example.ticket.sales.domain;

import java.time.Instant;
import java.util.List;

/** {@code paidAt} is null unless the Order is Paid. */
public record Order(long id, long customerId, long eventId, String eventName, OrderStatus status, List<Item> items,
		Instant expiresAt, Instant createdAt, Instant paidAt) {

	public Order {
		items = List.copyOf(items);
	}

	public double totalAmount() {
		return items.stream().mapToDouble(Item::unitPrice).sum();
	}

	public List<Long> seatIds() {
		return items.stream().map(Item::seatId).toList();
	}

	public record Item(long id, long seatId, String zoneName, String rowLabel, int seatNumber, double unitPrice) {

		public static final String DEFAULT_ZONE_NAME = "General Admission";
		public static final double DEFAULT_UNIT_PRICE = 0.0;

		/** Derives row and seat number from persisted seat labels until zones/prices exist in sales. */
		public static Item fromSeat(long seatId, String label) {
			if (label == null || label.isBlank()) {
				return new Item(seatId, seatId, DEFAULT_ZONE_NAME, "", 0, DEFAULT_UNIT_PRICE);
			}
			int split = label.length();
			while (split > 0 && isAsciiDigit(label.charAt(split - 1))) {
				split--;
			}
			if (split == label.length()) {
				return new Item(seatId, seatId, DEFAULT_ZONE_NAME, label, 0, DEFAULT_UNIT_PRICE);
			}
			String rowLabel = split == 0 ? "1" : label.substring(0, split);
			int seatNumber = parseSeatNumber(label.substring(split));
			return new Item(seatId, seatId, DEFAULT_ZONE_NAME, rowLabel, seatNumber, DEFAULT_UNIT_PRICE);
		}

		private static boolean isAsciiDigit(char ch) {
			return ch >= '0' && ch <= '9';
		}

		private static int parseSeatNumber(String digits) {
			try {
				return Integer.parseInt(digits);
			}
			catch (NumberFormatException e) {
				return 0;
			}
		}
	}
}
