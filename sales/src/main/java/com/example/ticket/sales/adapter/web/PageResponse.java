package com.example.ticket.sales.adapter.web;

import java.util.List;
import java.util.function.Function;

import com.example.ticket.sales.domain.Page;

/** The baseline's page shape. */
record PageResponse<T>(List<T> content, long totalElements, int totalPages, int size, int number) {

	static <D, T> PageResponse<T> from(Page<D> page, Function<D, T> map) {
		return new PageResponse<>(page.content().stream().map(map).toList(), page.totalElements(), page.totalPages(),
				page.request().size(), page.request().page());
	}
}
