package com.example.ticket.sales.domain;

public class OrderRejectedException extends RuntimeException {

	public OrderRejectedException(String message) {
		super(message);
	}
}
