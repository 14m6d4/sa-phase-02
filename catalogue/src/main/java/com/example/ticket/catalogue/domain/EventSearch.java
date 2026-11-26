package com.example.ticket.catalogue.domain;

import java.time.Instant;

public record EventSearch(String search, String city, Instant startsAfter, Instant startsBefore, int page,
		int size) {

	public static final int MAX_PAGE_SIZE = 100;

	public EventSearch {
		if (page < 0) {
			throw new IllegalArgumentException("page must be zero or greater");
		}
		if (size < 1 || size > MAX_PAGE_SIZE) {
			throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
		}
	}
}
