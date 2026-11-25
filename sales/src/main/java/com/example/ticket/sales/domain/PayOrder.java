package com.example.ticket.sales.domain;

/**
 * Pays an Order as #23 decides: the payment row is committed before the provider is called, the charge key is
 * the Order id, and a charge whose Order cannot become Paid is voided at once.
 */
public class PayOrder {

	private final Orders orders;
	private final PaymentProvider provider;

	public PayOrder(Orders orders, PaymentProvider provider) {
		this.orders = orders;
		this.provider = provider;
	}

	public Order pay(long customerId, long orderId) {
		if (orders.startPayment(customerId, orderId)) {
			provider.charge(orderId);
			if (!orders.completePayment(orderId)) {
				// a provider failure here leaves the payment unsettled; the orphan-charge voider retries it
				provider.voidCharge(orderId);
				orders.paymentVoided(orderId);
				throw new OrderNotPendingException("the order can no longer be paid; the charge was voided");
			}
		}
		return orders.find(customerId, orderId).orElseThrow();
	}
}
