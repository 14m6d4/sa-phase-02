package com.example.ticket.sales.domain;

/** The Customer cannot cancel the Order: its payment has started (#23). */
public class PaymentStartedException extends OrderRejectedException {

	public PaymentStartedException() {
		super("payment already started");
	}
}
