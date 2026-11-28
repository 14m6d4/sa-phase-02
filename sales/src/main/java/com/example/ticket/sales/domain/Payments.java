package com.example.ticket.sales.domain;

/**
 * Settles Order payments as #23 and #28 decide: commits the payment row before calling the provider with the
 * Order id as the charge key, voids any charge whose Order cannot become Paid, and runs the orphan-charge
 * voider outside any transaction or row lock.
 */
public class Payments {

	private final Orders orders;
	private final PaymentProvider provider;

	public Payments(Orders orders, PaymentProvider provider) {
		this.orders = orders;
		this.provider = provider;
	}

	/**
	 * Charges the provider for a Pending Order and marks it Paid; returns the Order unchanged without calling the
	 * provider when it is already Paid. If the Order can no longer become Paid after the charge, voids the charge
	 * and records it before throwing.
	 *
	 * @throws NotFoundException when the Customer has no such Order
	 * @throws OrderNotPendingException when the Order cannot be paid or its charge had to be voided
	 * @throws PaymentUnavailableException when the provider cannot be reached for the charge or its void
	 */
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

	/**
	 * One pass of the orphan-charge voider: voids each claimed Orphan charge through the provider, then records it
	 * voided. No transaction or lock is held across a provider call.
	 *
	 * @return how many charges it voided
	 */
	public int voidOrphanCharges() {
		int voided = 0;
		for (long orderId : orders.claimOrphanCharges()) {
			try {
				provider.voidCharge(orderId);
			}
			catch (PaymentUnavailableException e) {
				break; // the rest stay claimed until their claim lapses, then a later pass retries them
			}
			orders.paymentVoided(orderId);
			voided++;
		}
		return voided;
	}
}
