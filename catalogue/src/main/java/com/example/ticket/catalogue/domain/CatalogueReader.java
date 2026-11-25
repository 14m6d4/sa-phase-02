package com.example.ticket.catalogue.domain;

import java.util.List;
import java.util.Optional;

public interface CatalogueReader {

	EventPage search(EventSearch search);

	Optional<EventView> event(long eventId);

	Optional<SeatMapView> seatMapView(long eventId);

	default Optional<List<SeatZone>> seatMap(long eventId) {
		return seatMapView(eventId).map(SeatMapView::zones);
	}

}
