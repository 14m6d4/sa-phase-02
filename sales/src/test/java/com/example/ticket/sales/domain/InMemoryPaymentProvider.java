package com.example.ticket.sales.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;

/**
 * In-process {@link PaymentProvider} adapter for domain unit tests: implements the same idempotent charge and void
 * semantics as {@code payment-stub} without HTTP or Spring, with configurable failures and call recording.
 */
final class InMemoryPaymentProvider implements PaymentProvider {

	enum ChargeStatus {
		CAPTURED, VOIDED
	}

	private final Map<Long, ChargeStatus> charges = new LinkedHashMap<>();
	private final List<Long> chargeCalls = new ArrayList<>();
	private final List<Long> voidCalls = new ArrayList<>();
	private final Set<Long> failingCharges = new HashSet<>();
	private final Set<Long> failingVoids = new HashSet<>();
	private int captureCount;
	private LongConsumer onCharge = id -> {
	};
	private LongConsumer onVoid = id -> {
	};

	@Override
	public void charge(long orderId) {
		chargeCalls.add(orderId);
		onCharge.accept(orderId);
		if (failingCharges.contains(orderId)) {
			throw new PaymentUnavailableException(new RuntimeException("simulated charge failure for order " + orderId));
		}
		if (charges.putIfAbsent(orderId, ChargeStatus.CAPTURED) == null) {
			captureCount++;
		}
	}

	@Override
	public void voidCharge(long orderId) {
		voidCalls.add(orderId);
		onVoid.accept(orderId);
		if (failingVoids.contains(orderId)) {
			throw new PaymentUnavailableException(new RuntimeException("simulated void failure for order " + orderId));
		}
		charges.put(orderId, ChargeStatus.VOIDED);
	}

	void failChargeFor(long orderId) {
		failingCharges.add(orderId);
	}

	void failVoidFor(long orderId) {
		failingVoids.add(orderId);
	}

	void onCharge(LongConsumer hook) {
		onCharge = hook;
	}

	void onVoid(LongConsumer hook) {
		onVoid = hook;
	}

	/** Seeds an already-captured charge (e.g. a charge captured before a crash). */
	void seedCaptured(long orderId) {
		if (charges.putIfAbsent(orderId, ChargeStatus.CAPTURED) == null) {
			captureCount++;
		}
	}

	Optional<ChargeStatus> status(long orderId) {
		return Optional.ofNullable(charges.get(orderId));
	}

	Map<Long, ChargeStatus> charges() {
		return Collections.unmodifiableMap(charges);
	}

	List<Long> chargeCalls() {
		return List.copyOf(chargeCalls);
	}

	List<Long> voidCalls() {
		return List.copyOf(voidCalls);
	}

	int captureCount() {
		return captureCount;
	}
}
