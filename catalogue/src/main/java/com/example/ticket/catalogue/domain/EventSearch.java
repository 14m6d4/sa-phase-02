package com.example.ticket.catalogue.domain;

import java.time.Instant;

public record EventSearch(String search, String city, Instant startsAfter, Instant startsBefore, int page,
		int size) {
}
