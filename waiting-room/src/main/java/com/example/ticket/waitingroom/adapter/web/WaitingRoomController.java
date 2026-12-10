package com.example.ticket.waitingroom.adapter.web;

import java.time.Instant;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ticket.waitingroom.domain.AddressFullException;
import com.example.ticket.waitingroom.domain.NotGatedException;
import com.example.ticket.waitingroom.domain.NotInWaitingRoomException;
import com.example.ticket.waitingroom.domain.Standing;
import com.example.ticket.waitingroom.domain.WaitingRoom;
import com.example.ticket.waitingroom.domain.WaitingRoomUnavailableException;
import com.fasterxml.jackson.annotation.JsonInclude;

import jakarta.servlet.http.HttpServletRequest;

/** The Waiting Room of docs/api/openapi.yaml: join, then poll until admitted. The Customer is the token subject. */
@RestController
@RequestMapping("/api/v1/events/{eventId}/waiting-room")
class WaitingRoomController {

	private final WaitingRoom waitingRoom;

	WaitingRoomController(WaitingRoom waitingRoom) {
		this.waitingRoom = waitingRoom;
	}

	/**
	 * The gateway overwrites {@code X-Forwarded-For} with the peer address it saw, and only the gateway reaches this
	 * port, so the header is the client's address; without it (no gateway in front) the peer is.
	 */
	@PostMapping
	ResponseEntity<WaitingRoomResponse> join(@AuthenticationPrincipal Jwt token, @PathVariable long eventId,
			@RequestHeader(name = "X-Forwarded-For", required = false) String forwardedFor, HttpServletRequest request) {
		String address = forwardedFor == null || forwardedFor.isBlank() ? request.getRemoteAddr() : forwardedFor.strip();
		return answer(HttpStatus.ACCEPTED, waitingRoom.join(customer(token), eventId, address));
	}

	@GetMapping
	ResponseEntity<WaitingRoomResponse> standing(@AuthenticationPrincipal Jwt token, @PathVariable long eventId) {
		return answer(HttpStatus.OK, waitingRoom.standing(customer(token), eventId));
	}

	@ExceptionHandler({ NotGatedException.class, NotInWaitingRoomException.class })
	ProblemDetail notFound(RuntimeException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(AddressFullException.class)
	ProblemDetail addressFull(AddressFullException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

	/** Fails closed: nobody joins or is admitted while the line cannot be read. */
	@ExceptionHandler(WaitingRoomUnavailableException.class)
	ResponseEntity<ProblemDetail> unavailable(WaitingRoomUnavailableException e) {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1")
			.body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage()));
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ProblemDetail typeMismatch() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request parameter");
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	ProblemDetail unreadableBody() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request");
	}

	private static ResponseEntity<WaitingRoomResponse> answer(HttpStatus status, Standing standing) {
		var response = ResponseEntity.status(status);
		if (!standing.admitted()) {
			response.header(HttpHeaders.RETRY_AFTER, Long.toString(standing.retryAfterSeconds()));
		}
		return response.body(WaitingRoomResponse.from(standing));
	}

	private static long customer(Jwt token) {
		return Long.parseLong(token.getSubject());
	}

	enum State {
		WAITING, ADMITTED
	}

	/** {@code position} counts the Customers ahead, absent once admitted. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record WaitingRoomResponse(State status, Long position, String admissionToken, Instant admissionExpiresAt) {

		static WaitingRoomResponse from(Standing s) {
			return s.admitted() ? new WaitingRoomResponse(State.ADMITTED, null, s.admissionToken(), s.admissionExpiresAt())
					: new WaitingRoomResponse(State.WAITING, s.ahead(), null, null);
		}
	}
}
