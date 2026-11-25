package com.example.ticket.catalogue.domain;

import java.util.List;

/** Seat Map zones and optional projection revision read in the same snapshot (#37). */
public record SeatMapView(List<SeatZone> zones, Long revision) {
}
