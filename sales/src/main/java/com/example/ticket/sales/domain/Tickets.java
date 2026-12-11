package com.example.ticket.sales.domain;

import java.util.Optional;

/** Port to the Tickets issued when an Order is Paid. */
public interface Tickets {

	/** The Customer's Tickets, newest first, optionally of one Event and one status. */
	Page<Ticket> mine(long customerId, Long eventId, TicketStatus status, PageRequest page);

	/** The Customer's Ticket; another Customer's reads as absent. */
	Optional<Ticket> find(long customerId, long ticketId);
}
