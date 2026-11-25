package com.example.ticket.catalogue.domain;

import java.util.List;

public record EventPage(List<EventView> content, long totalElements, int totalPages, int size, int number) {
}
