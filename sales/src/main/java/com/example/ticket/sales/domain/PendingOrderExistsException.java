package com.example.ticket.sales.domain;

/** The Customer already has a Pending Order for the Event: a double click. */
public class PendingOrderExistsException extends OrderRejectedException {

	private final long orderId;

	public PendingOrderExistsException(long orderId) {
		super("a pending order already exists for this event");
		this.orderId = orderId;
	}

	/** The Customer's Pending Order that blocks a new one. */
	public long orderId() {
		return orderId;
	}
}
