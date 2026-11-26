package com.example.ticket.catalogue.adapter.web;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ticket.catalogue.domain.CatalogueReader;
import com.example.ticket.catalogue.domain.EventPage;
import com.example.ticket.catalogue.domain.EventSearch;
import com.example.ticket.catalogue.domain.EventView;
import com.example.ticket.catalogue.domain.SeatStatus;
import com.example.ticket.catalogue.domain.SeatView;
import com.example.ticket.catalogue.domain.SeatZone;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/events")
class CatalogueController {

	private final CatalogueReader catalogue;

	private final JsonMapper json;

	CatalogueController(CatalogueReader catalogue, JsonMapper json) {
		this.catalogue = catalogue;
		this.json = json;
	}

	@GetMapping
	PageEventResponse events(@RequestParam(required = false) String search,
			@RequestParam(required = false) String city, @RequestParam(required = false) String startsAfter,
			@RequestParam(required = false) String startsBefore, @RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "12") int size) {
		return PageEventResponse.from(catalogue.search(new EventSearch(search, city, instant(startsAfter, "startsAfter"),
				instant(startsBefore, "startsBefore"), page, size)));
	}

	@GetMapping("/{eventId}")
	EventResponse event(@PathVariable long eventId) {
		return catalogue.event(eventId).map(EventResponse::from).orElseThrow(NoSuchElementException::new);
	}

	@GetMapping("/{eventId}/seats")
	ResponseEntity<byte[]> seats(@PathVariable long eventId, HttpServletRequest request,
			HttpServletResponse response) {
		var view = catalogue.seatMapView(eventId).orElseThrow(NoSuchElementException::new);
		byte[] body = json.writeValueAsBytes(view.zones().stream().map(SeatZoneResponse::from).toList());
		String etag = etag(body);
		if (new ServletWebRequest(request, response).checkNotModified(etag)) {
			return ResponseEntity.status(HttpStatus.NOT_MODIFIED).build();
		}
		var ok = ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON);
		if (view.revision() != null) {
			ok.header("X-Seat-Map-Revision", Long.toString(view.revision()));
		}
		return ok.body(body);
	}

	@ExceptionHandler(NoSuchElementException.class)
	ProblemDetail notFound() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "no such event");
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ProblemDetail typeMismatch() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request parameter");
	}

	private static Instant instant(String value, String name) {
		if (value == null) {
			return null;
		}
		try {
			return OffsetDateTime.parse(value).toInstant();
		}
		catch (DateTimeParseException e) {
			throw new IllegalArgumentException(name + " must be an ISO-8601 date-time");
		}
	}

	private static String etag(byte[] body) {
		try {
			return "\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)) + "\"";
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	record EventResponse(long id, String name, String description, String category, String venue, String city,
			String startsAt, String endsAt, String status, int maxSeatsPerUser, int holdDurationMinutes,
			int totalSeats, boolean gated) {

		static EventResponse from(EventView event) {
			return new EventResponse(event.id(), event.name(), event.description(), event.category(), event.venue(),
					event.city(), event.startsAt().toString(), event.endsAt().toString(), event.status().name(),
					event.maxSeatsPerUser(), event.holdDurationMinutes(), event.totalSeats(), event.gated());
		}
	}

	record PageEventResponse(List<EventResponse> content, long totalElements, int totalPages, int size, int number) {

		static PageEventResponse from(EventPage page) {
			return new PageEventResponse(page.content().stream().map(EventResponse::from).toList(),
					page.totalElements(), page.totalPages(), page.size(), page.number());
		}
	}

	record SeatZoneResponse(long id, String name, double price, List<SeatResponse> seats) {

		static SeatZoneResponse from(SeatZone zone) {
			return new SeatZoneResponse(zone.id(), zone.name(), zone.price(),
					zone.seats().stream().map(SeatResponse::from).toList());
		}
	}

	record SeatResponse(long id, int rowIndex, int seatNumber, String status) {

		static SeatResponse from(SeatView seat) {
			return new SeatResponse(seat.id(), seat.rowIndex(), seat.seatNumber(), status(seat.status()));
		}

		private static String status(SeatStatus status) {
			return status == null ? SeatStatus.AVAILABLE.name() : status.name();
		}
	}

}
