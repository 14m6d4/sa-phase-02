package com.example.ticket.sales.domain;

import java.util.List;

/** One page of a list and the size of the whole list. */
public record Page<T>(List<T> content, long totalElements, PageRequest request) {

	public Page {
		content = List.copyOf(content);
	}

	public int totalPages() {
		return (int) ((totalElements + request.size() - 1) / request.size());
	}
}
