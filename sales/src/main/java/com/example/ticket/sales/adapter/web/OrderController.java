package com.example.ticket.sales.adapter.web;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ticket.sales.domain.AdmissionRequiredException;
import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderNotPendingException;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PayOrder;
import com.example.ticket.sales.domain.PaymentUnavailableException;
import com.example.ticket.sales.domain.PendingOrderExistsException;
import com.example.ticket.sales.domain.PlaceOrder;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

@RestController
@RequestMapping("/api/v1/orders")
class OrderController {

	private final PlaceOrder placeOrder;
	private final PayOrder payOrder;
	private final Orders orders;

	OrderController(PlaceOrder placeOrder, PayOrder payOrder, Orders orders) {
		this.placeOrder = placeOrder;
		this.payOrder = payOrder;
		this.orders = orders;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	OrderResponse create(@AuthenticationPrincipal Jwt token, @Valid @RequestBody CreateOrderRequest request,
			@RequestHeader(name = "X-Admission-Token", required = false) String admissionToken) {
		long customerId = Long.parseLong(token.getSubject());
		return OrderResponse.from(placeOrder.place(customerId, request.eventId(), request.seatIds(), admissionToken));
	}

	@GetMapping("/{orderId}")
	OrderResponse read(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		return orders.find(Long.parseLong(token.getSubject()), orderId).map(OrderResponse::from)
			.orElseThrow(() -> new NotFoundException("no such order"));
	}

	/** Idempotent: parallel and repeated calls charge once and all answer the Paid Order. */
	@PostMapping("/{orderId}/pay")
	OrderResponse pay(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		return OrderResponse.from(payOrder.pay(Long.parseLong(token.getSubject()), orderId));
	}

	@DeleteMapping("/{orderId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void cancel(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		orders.cancel(Long.parseLong(token.getSubject()), orderId);
	}

	@ExceptionHandler(OrderNotPendingException.class)
	ProblemDetail notPending(OrderNotPendingException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler(PaymentUnavailableException.class)
	ProblemDetail paymentUnavailable(PaymentUnavailableException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
	}

	@ExceptionHandler(OrderRejectedException.class)
	ProblemDetail rejected(OrderRejectedException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

	@ExceptionHandler(AdmissionRequiredException.class)
	ProblemDetail admissionRequired(AdmissionRequiredException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.getMessage());
	}

	@ExceptionHandler(NotFoundException.class)
	ProblemDetail notFound(NotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(PendingOrderExistsException.class)
	ProblemDetail pendingOrderExists(PendingOrderExistsException e) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
		problem.setProperty("orderId", e.orderId());
		return problem;
	}

	/**
	 * A lock held past lock_timeout (200 ms) is contention, so it fails fast like a claimed Seat. An unreachable
	 * database is 503, as everywhere in sales (DatabaseUnavailable); this handler would otherwise shadow that one.
	 */
	@ExceptionHandler(DataAccessException.class)
	ResponseEntity<ProblemDetail> contended(DataAccessException e) {
		if (NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
			return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "busy, try again"));
		}
		if (DatabaseUnavailable.matches(e)) {
			return DatabaseUnavailable.answer();
		}
		throw e;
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

	record CreateOrderRequest(@NotNull Long eventId, @NotEmpty List<@NotNull Long> seatIds) {
	}

	// ponytail: totalAmount and the items' id, zoneName, rowLabel, seatNumber and unitPrice are left out
	// until Seat zones and prices exist ("expire orders with sweeper and add event admin api", #29); the
	// contract marks no field required.
	record OrderResponse(long id, String orderCode, long eventId, String eventName, OrderStatus status, Instant expiresAt,
			Instant createdAt, Instant paidAt, List<Item> items) {

		static OrderResponse from(Order o) {
			return new OrderResponse(o.id(), orderCode(o), o.eventId(), o.eventName(), o.status(), o.expiresAt(),
					o.createdAt(), o.paidAt(), o.seatIds().stream().map(Item::new).toList());
		}

		/** The baseline's TKR-yyyyMMdd-XXXXXX shape, derived from the id so it needs no column. */
		private static String orderCode(Order o) {
			return "TKR-%s-%06X".formatted(DateTimeFormatter.BASIC_ISO_DATE.withZone(ZoneOffset.UTC).format(o.createdAt()), o.id());
		}
	}

	record Item(long seatId) {
	}
}
