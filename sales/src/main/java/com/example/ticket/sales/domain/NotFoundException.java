package com.example.ticket.sales.domain;

/** The request names an Event or Seat that does not exist. */
public class NotFoundException extends RuntimeException {

	public NotFoundException(String message) {
		super(message);
	}
}
