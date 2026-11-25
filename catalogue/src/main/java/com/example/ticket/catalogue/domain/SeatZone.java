package com.example.ticket.catalogue.domain;

import java.util.List;

public record SeatZone(long id, String name, double price, List<SeatView> seats) {
}
