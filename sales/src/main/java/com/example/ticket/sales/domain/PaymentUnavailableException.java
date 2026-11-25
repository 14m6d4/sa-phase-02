package com.example.ticket.sales.domain;

/** The payment provider failed, timed out, or the circuit breaker is open: the Customer may retry. */
public class PaymentUnavailableException extends RuntimeException {

	public PaymentUnavailableException(Throwable cause) {
		super("payment provider unavailable, try again", cause);
	}
}
