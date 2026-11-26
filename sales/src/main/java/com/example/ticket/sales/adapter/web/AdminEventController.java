package com.example.ticket.sales.adapter.web;

import java.time.Instant;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ticket.sales.domain.Event;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.NotFoundException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** Admin only (common-security): create an Event, open its sale, cancel it. */
@RestController
@RequestMapping("/api/v1/admin/events")
class AdminEventController {

	private final Events events;

	AdminEventController(Events events) {
		this.events = events;
	}

	@GetMapping
	PageEventResponse list(@RequestParam(required = false) String search,
			@RequestParam(required = false) EventStatus status, @RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "12") int size) {
		return PageEventResponse.from(events.list(new Events.EventQuery(search, status, page, size)));
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	EventResponse create(@Valid @RequestBody CreateEventRequest r) {
		if (!r.endsAt().isAfter(r.startsAt())) {
			throw new IllegalArgumentException("endsAt must be after startsAt");
		}
		return EventResponse.from(events.create(new Events.NewEvent(r.name(), r.description(), r.category(), r.venue(),
				r.city(), r.startsAt(), r.endsAt(), r.maxSeatsPerUser() == null ? 2 : r.maxSeatsPerUser(),
				r.holdDurationMinutes() == null ? 10 : r.holdDurationMinutes(), Boolean.TRUE.equals(r.gated()),
				r.totalSeats())));
	}

	@PatchMapping("/{eventId}")
	EventResponse update(@PathVariable long eventId, @Valid @RequestBody UpdateEventRequest request) {
		return EventResponse.from(events.changeStatus(eventId, request.status()));
	}

	@ExceptionHandler(NotFoundException.class)
	ProblemDetail notFound(NotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ProblemDetail validationFailed() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request");
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ProblemDetail typeMismatch() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request parameter");
	}

	record CreateEventRequest(@NotBlank String name, String description, String category, @NotBlank String venue,
			String city, @NotNull @Future Instant startsAt, @NotNull Instant endsAt,
			@NotNull @Positive @Max(100_000) Integer totalSeats, @Positive Integer maxSeatsPerUser,
			@Positive Integer holdDurationMinutes, Boolean gated) {
	}

	/** Only the status changes; the contract's other fields are not editable. */
	record UpdateEventRequest(@NotNull EventStatus status) {
	}

	record EventResponse(long id, String name, String description, String category, String venue, String city,
			EventStatus status, Instant startsAt, Instant endsAt, int maxSeatsPerUser, int holdDurationMinutes,
			int totalSeats, boolean gated) {

		static EventResponse from(Event e) {
			return new EventResponse(e.id(), e.name(), e.description(), e.category(), e.venue(), e.city(), e.status(),
					e.startsAt(), e.endsAt(), e.seatCap(), e.holdMinutes(), e.totalSeats(), e.gated());
		}
	}

	record PageEventResponse(List<EventResponse> content, long totalElements, int totalPages, int size, int number) {

		static PageEventResponse from(Events.EventPage page) {
			return new PageEventResponse(page.content().stream().map(EventResponse::from).toList(),
					page.totalElements(), page.totalPages(), page.size(), page.number());
		}
	}
}
