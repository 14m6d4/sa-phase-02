package com.example.ticket.sales.domain;

/**
 * The orphan-charge voider of #23, one pass: voids each claimed Orphan charge through the provider, then
 * records it voided. No transaction or lock is held across a provider call.
 */
public class VoidOrphanCharges {

	private final Orders orders;
	private final PaymentProvider provider;

	public VoidOrphanCharges(Orders orders, PaymentProvider provider) {
		this.orders = orders;
		this.provider = provider;
	}

	/** @return how many charges it voided */
	public int run() {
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
