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
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderRejectedException;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.PlaceOrder;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

@RestController
@RequestMapping("/api/v1/orders")
class OrderController {

	private final PlaceOrder placeOrder;

	OrderController(PlaceOrder placeOrder) {
		this.placeOrder = placeOrder;
	}

	// ponytail: Customer from a header until "issue asymmetric access tokens verified via jwks"
	// replaces it with common-security token verification.
	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	OrderResponse create(@RequestHeader("X-Customer-Id") long customerId, @Valid @RequestBody CreateOrderRequest request) {
		return OrderResponse.from(placeOrder.place(customerId, request.eventId(), request.seatIds()));
	}

	@ExceptionHandler(OrderRejectedException.class)
	ProblemDetail rejected(OrderRejectedException e) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
		if (e.existingOrderId() != null) {
			problem.setProperty("orderId", e.existingOrderId());
		}
		return problem;
	}

	/** A lock held past lock_timeout (200 ms) is contention, so it fails fast like a claimed Seat. */
	@ExceptionHandler(DataAccessException.class)
	ProblemDetail contended(DataAccessException e) {
		if (NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
			return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "busy, try again");
		}
		throw e;
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	record CreateOrderRequest(@NotNull Long eventId, @NotEmpty List<@NotNull Long> seatIds) {
	}

	// ponytail: totalAmount, paidAt and the items' id, zoneName, rowLabel, seatNumber and unitPrice are
	// left out until Seat zones and prices exist ("expire orders with sweeper and add event admin api",
	// #29) and Paid exists ("pay orders via payment-stub", #28); the contract marks no field required.
	record OrderResponse(long id, String orderCode, long eventId, String eventName, OrderStatus status, Instant expiresAt,
			Instant createdAt, List<Item> items) {

		static OrderResponse from(Order o) {
			return new OrderResponse(o.id(), orderCode(o), o.eventId(), o.eventName(), o.status(), o.expiresAt(),
					o.createdAt(), o.seatIds().stream().map(Item::new).toList());
		}

		/** The baseline's TKR-yyyyMMdd-XXXXXX shape, derived from the id so it needs no column. */
		private static String orderCode(Order o) {
			return "TKR-%s-%06X".formatted(DateTimeFormatter.BASIC_ISO_DATE.withZone(ZoneOffset.UTC).format(o.createdAt()), o.id());
		}
	}

	record Item(long seatId) {
	}
}
