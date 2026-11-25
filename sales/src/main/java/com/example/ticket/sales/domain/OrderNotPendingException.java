package com.example.ticket.sales.domain;

/** The Order cannot be paid or cancelled any more: it is not Pending, or its Hold has lapsed. */
public class OrderNotPendingException extends RuntimeException {

	public OrderNotPendingException(String message) {
		super(message);
	}
}
