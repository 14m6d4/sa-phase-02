package com.example.ticket.sales.adapter.web;

import java.time.Instant;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.sales.domain.NotFoundException;
import com.example.ticket.sales.domain.PageRequest;
import com.example.ticket.sales.domain.Ticket;
import com.example.ticket.sales.domain.TicketStatus;
import com.example.ticket.sales.domain.Tickets;

@RestController
@RequestMapping("/api/v1/tickets")
class TicketController {

	private final Tickets tickets;

	TicketController(Tickets tickets) {
		this.tickets = tickets;
	}

	@GetMapping("/my")
	PageResponse<TicketResponse> mine(@AuthenticationPrincipal Jwt token, @RequestParam(required = false) Long eventId,
			@RequestParam(required = false) TicketStatus status, @RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "10") int size) {
		return PageResponse.from(tickets.mine(Long.parseLong(token.getSubject()), eventId, status,
				new PageRequest(page, size)), TicketResponse::from);
	}

	@GetMapping("/{ticketId}")
	TicketResponse read(@AuthenticationPrincipal Jwt token, @PathVariable long ticketId) {
		return tickets.find(Long.parseLong(token.getSubject()), ticketId).map(TicketResponse::from)
			.orElseThrow(() -> new NotFoundException("no such ticket"));
	}

	record TicketResponse(long id, String ticketCode, long orderId, String orderCode, long eventId, String eventName,
			String venue, String city, Instant eventStartsAt, String zoneName, String rowLabel, int seatNumber,
			double unitPrice, TicketStatus status, Instant purchasedAt) {

		/** The baseline's ticket code: the Order code, then -T and the Ticket id. */
		static TicketResponse from(Ticket t) {
			String orderCode = OrderController.orderCodeOf(t.orderId(), t.orderCreatedAt());
			return new TicketResponse(t.id(), orderCode + "-T" + t.id(), t.orderId(), orderCode, t.eventId(),
					t.eventName(), t.venue(), t.city(), t.eventStartsAt(), t.seat().zoneName(), t.seat().rowLabel(),
					t.seat().seatNumber(), t.seat().unitPrice(), t.status(), t.purchasedAt());
		}
	}
}
