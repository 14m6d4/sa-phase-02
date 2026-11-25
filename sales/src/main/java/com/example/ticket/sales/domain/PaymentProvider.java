package com.example.ticket.sales.domain;

/**
 * Port to the payment provider. The key of a charge is the Order id, so charging the same Order again charges
 * nothing more, and voiding a key nobody charged is a no-op.
 *
 * <p>Both throw {@link PaymentUnavailableException} when the provider fails, times out or is cut off by the
 * circuit breaker.
 */
public interface PaymentProvider {

	void charge(long orderId);

	void voidCharge(long orderId);
}
