package com.example.ticket.sales.domain;

public class OrderRejectedException extends RuntimeException {

	private final Long existingOrderId;

	public OrderRejectedException(String message) {
		this(message, null);
	}

	/** @param existingOrderId the Customer's Pending Order that blocks a new one, or null */
	public OrderRejectedException(String message, Long existingOrderId) {
		super(message);
		this.existingOrderId = existingOrderId;
	}

	public Long existingOrderId() {
		return existingOrderId;
	}
}
