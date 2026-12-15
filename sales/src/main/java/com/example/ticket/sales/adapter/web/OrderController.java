package com.example.ticket.sales.adapter.web;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.OrderStatus;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PageRequest;
import com.example.ticket.sales.domain.Payments;
import com.example.ticket.sales.domain.PlaceOrder;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

@RestController
@RequestMapping("/api/v1/orders")
class OrderController {

	private final PlaceOrder placeOrder;
	private final Payments payments;
	private final Orders orders;

	OrderController(PlaceOrder placeOrder, Payments payments, Orders orders) {
		this.placeOrder = placeOrder;
		this.payments = payments;
		this.orders = orders;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	OrderResponse create(@AuthenticationPrincipal Jwt token, @Valid @RequestBody CreateOrderRequest request,
			@RequestHeader(name = "X-Admission-Token", required = false) String admissionToken) {
		long customerId = Long.parseLong(token.getSubject());
		return OrderResponse.from(placeOrder.place(customerId, request.eventId(), request.seatIds(), admissionToken));
	}

	@GetMapping("/my")
	PageResponse<OrderSummary> mine(@AuthenticationPrincipal Jwt token, @RequestParam(required = false) OrderStatus status,
			@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "10") int size) {
		return PageResponse.from(orders.mine(Long.parseLong(token.getSubject()), status, new PageRequest(page, size)),
				OrderSummary::from);
	}

	@GetMapping("/{orderId}")
	OrderResponse read(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		return orders.find(Long.parseLong(token.getSubject()), orderId).map(OrderResponse::from)
			.orElseThrow(() -> new NotFoundException("no such order"));
	}

	/** Idempotent: parallel and repeated calls charge once and all answer the Paid Order. */
	@PostMapping("/{orderId}/pay")
	OrderResponse pay(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		return OrderResponse.from(payments.pay(Long.parseLong(token.getSubject()), orderId));
	}

	@DeleteMapping("/{orderId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void cancel(@AuthenticationPrincipal Jwt token, @PathVariable long orderId) {
		orders.cancel(Long.parseLong(token.getSubject()), orderId);
	}

	record CreateOrderRequest(@NotNull Long eventId, @NotEmpty List<@NotNull Long> seatIds) {
	}

	record OrderResponse(long id, String orderCode, long eventId, String eventName, OrderStatus status,
			double totalAmount, Instant expiresAt, Instant createdAt, Instant paidAt, List<Item> items) {

		static OrderResponse from(Order o) {
			return new OrderResponse(o.id(), orderCodeOf(o.id(), o.createdAt()), o.eventId(), o.eventName(), o.status(), o.totalAmount(),
					o.expiresAt(), o.createdAt(), o.paidAt(), o.items().stream().map(Item::from).toList());
		}

	}

	/** The baseline's TKR-yyyyMMdd-XXXXXX shape, derived from the id so it needs no column. */
	static String orderCodeOf(long orderId, Instant createdAt) {
		return "TKR-%s-%06X".formatted(DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC).format(createdAt), orderId);
	}

	record OrderSummary(long id, String orderCode, long eventId, String eventName, OrderStatus status,
			double totalAmount, Instant expiresAt, Instant paidAt, Instant createdAt) {

		static OrderSummary from(Order o) {
			return new OrderSummary(o.id(), orderCodeOf(o.id(), o.createdAt()), o.eventId(), o.eventName(), o.status(),
					o.totalAmount(), o.expiresAt(), o.paidAt(), o.createdAt());
		}
	}

	record Item(long id, long seatId, String zoneName, String rowLabel, int seatNumber, double unitPrice) {

		static Item from(Order.Item item) {
			return new Item(item.id(), item.seatId(), item.zoneName(), item.rowLabel(), item.seatNumber(),
					item.unitPrice());
		}
	}
}
