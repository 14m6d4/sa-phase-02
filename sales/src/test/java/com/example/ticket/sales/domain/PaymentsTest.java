package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ticket.sales.domain.InMemoryPaymentProvider.ChargeStatus;

/** Fast, framework-free unit tests for {@link Payments} against an in-process {@link PaymentProvider}. */
class PaymentsTest {

	private static final Instant CREATED_AT = Instant.parse("2026-11-28T10:00:00Z");
	private static final Instant EXPIRES_AT = CREATED_AT.plusSeconds(600);
	private static final Instant PAID_AT = CREATED_AT.plusSeconds(15);

	private List<String> trace;
	private FakeOrders orders;
	private InMemoryPaymentProvider provider;
	private Payments payments;

	@BeforeEach
	void setUp() {
		trace = new ArrayList<>();
		orders = new FakeOrders(trace);
		provider = new InMemoryPaymentProvider(trace::add);
		payments = new Payments(orders, provider);
	}

	@Test
	void chargeSucceedsAndCompletePaymentReturnsTrueMarksOrderPaid() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));

		Order paid = payments.pay(1L, 10L);

		assertThat(paid.id()).isEqualTo(10L);
		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(paid.paidAt()).isEqualTo(PAID_AT);
		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.CAPTURED);
		assertThat(provider.chargeCalls()).containsExactly(10L);
		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10", "find:1:10");
	}

	@Test
	void completePaymentFalseVoidsChargeRecordsVoidAndThrowsOrderNotPending() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		orders.rejectCompletion(10L);

		assertThatThrownBy(() -> payments.pay(1L, 10L))
			.isInstanceOf(OrderNotPendingException.class)
			.hasMessage("the order can no longer be paid; the charge was voided");

		assertThat(provider.status(10L)).contains(ChargeStatus.VOIDED);
		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10",
				"voidCharge:10", "paymentVoided:10");

		// a later pay attempt against the same Pending Order with a voided payment must fail before charging
		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(OrderNotPendingException.class);
		assertThat(provider.chargeCalls()).containsExactly(10L);
	}

	@Test
	void startPaymentFalseForAlreadyPaidOrderReturnsPaidOrderWithoutCallingProvider() {
		Order existing = order(10L, 1L, OrderStatus.PAID, PAID_AT);
		orders.add(existing);

		Order result = payments.pay(1L, 10L);

		assertThat(result).isEqualTo(existing);
		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "find:1:10");
	}

	@Test
	void parallelCompletionDuringChargeReturnsPaidOrderWithoutVoiding() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		provider.onCharge(orders::completePayment);

		Order paid = payments.pay(1L, 10L);

		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(paid.paidAt()).isEqualTo(PAID_AT);
		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.CAPTURED);
		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10",
				"completePayment:10", "find:1:10");
	}

	@Test
	void retryAfterPriorCaptureCompletesWithSameKeyWithoutChargingTwice() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		provider.seedCaptured(10L);

		Order paid = payments.pay(1L, 10L);

		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.CAPTURED);
		assertThat(provider.chargeCalls()).containsExactly(10L);
		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
	}

	@Test
	void startPaymentFailureDoesNotCallProvider() {
		orders.add(order(10L, 1L, OrderStatus.EXPIRED, null));

		assertThatThrownBy(() -> payments.pay(1L, 999L)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(2L, 10L)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(OrderNotPendingException.class);

		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.paymentStatus(10L)).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:999", "startPayment:2:10", "startPayment:1:10");
	}

	@Test
	void chargeUnavailablePropagatesWithoutCompletingOrVoiding() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		provider.failChargeFor(10L);

		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(PaymentUnavailableException.class);

		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.STARTED);
		assertThat(provider.chargeCalls()).containsExactly(10L);
		assertThat(provider.charges()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10");
	}

	@Test
	void voidUnavailableAfterRejectedCompletionPropagatesWithoutRecordingVoid() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		orders.rejectCompletion(10L);
		provider.failVoidFor(10L);

		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(PaymentUnavailableException.class);

		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).containsExactly(10L);
		assertThat(orders.paymentStatus(10L)).contains(FakeOrders.PaymentStatus.STARTED);
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10", "voidCharge:10");
	}

	@Test
	void voidOrphanChargesVoidsEachClaimedChargeAndRecordsIt() {
		provider.seedCaptured(101L);
		provider.seedCaptured(102L);
		// 103 was never captured at the provider (e.g. crashed before the call): voiding an uncharged key records it
		// voided so a late charge cannot capture it
		orders.seedOrphan(101L);
		orders.seedOrphan(102L);
		orders.seedOrphan(103L);

		int voided = payments.voidOrphanCharges();

		assertThat(voided).isEqualTo(3);
		assertThat(provider.voidCalls()).containsExactly(101L, 102L, 103L);
		assertThat(provider.status(101L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(102L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(103L)).contains(ChargeStatus.VOIDED);
		assertThat(orders.paymentStatus(101L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(orders.paymentStatus(102L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(orders.paymentStatus(103L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(orders.isClaimed(101L)).isFalse();
		assertThat(orders.isClaimed(102L)).isFalse();
		assertThat(orders.isClaimed(103L)).isFalse();
		assertThat(trace).containsExactly("claimOrphanCharges", "voidCharge:101", "paymentVoided:101",
				"voidCharge:102", "paymentVoided:102", "voidCharge:103", "paymentVoided:103");
	}

	@Test
	void voidOrphanChargesStopsAtFirstUnavailableAndLeavesRemainingClaimed() {
		provider.seedCaptured(101L);
		provider.seedCaptured(102L);
		provider.seedCaptured(103L);
		provider.failVoidFor(102L);
		orders.seedOrphan(101L);
		orders.seedOrphan(102L);
		orders.seedOrphan(103L);

		int voided = payments.voidOrphanCharges();

		assertThat(voided).isEqualTo(1);
		assertThat(provider.voidCalls()).containsExactly(101L, 102L);
		assertThat(provider.status(101L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(102L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.status(103L)).contains(ChargeStatus.CAPTURED);
		assertThat(orders.paymentStatus(101L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(orders.isClaimed(101L)).isFalse();
		assertThat(orders.paymentStatus(102L)).contains(FakeOrders.PaymentStatus.STARTED);
		assertThat(orders.isClaimed(102L)).isTrue();
		assertThat(orders.paymentStatus(103L)).contains(FakeOrders.PaymentStatus.STARTED);
		assertThat(orders.isClaimed(103L)).isTrue();
		assertThat(trace).containsExactly("claimOrphanCharges", "voidCharge:101", "paymentVoided:101",
				"voidCharge:102");

		// an immediate second pass sees nothing while the remaining claims have not lapsed
		assertThat(payments.voidOrphanCharges()).isZero();
		assertThat(provider.voidCalls()).containsExactly(101L, 102L);

		// once the claim lapses and the provider recovers, a later pass voids the remaining orphans
		orders.expireOrphanClaims();
		provider.succeedVoidFor(102L);
		assertThat(payments.voidOrphanCharges()).isEqualTo(2);
		assertThat(provider.status(102L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(103L)).contains(ChargeStatus.VOIDED);
		assertThat(orders.paymentStatus(102L)).contains(FakeOrders.PaymentStatus.VOIDED);
		assertThat(orders.paymentStatus(103L)).contains(FakeOrders.PaymentStatus.VOIDED);
	}

	@Test
	void voidOrphanChargesWithNoClaimedOrphansReturnsZeroWithoutCallingProvider() {
		int voided = payments.voidOrphanCharges();

		assertThat(voided).isZero();
		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(trace).containsExactly("claimOrphanCharges");
	}

	@Test
	void inMemoryProviderTreatsRepeatedChargesAndVoidsAsIdempotent() {
		provider.charge(50L);
		provider.charge(50L);
		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(50L)).contains(ChargeStatus.CAPTURED);

		provider.voidCharge(50L);
		provider.voidCharge(50L);
		assertThat(provider.status(50L)).contains(ChargeStatus.VOIDED);

		provider.voidCharge(60L);
		assertThat(provider.status(60L)).contains(ChargeStatus.VOIDED);
		provider.charge(60L);
		assertThat(provider.status(60L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.captureCount()).isEqualTo(1);
	}

	private static Order order(long orderId, long customerId, OrderStatus status, Instant paidAt) {
		return new Order(orderId, customerId, 7L, "Gala", status,
				List.of(Order.Item.fromSeat(100L, "A1")), EXPIRES_AT, CREATED_AT, paidAt);
	}

	private static final class FakeOrders implements Orders {

		enum PaymentStatus {
			STARTED, CAPTURED, VOIDED
		}

		private static final class PaymentRow {

			PaymentStatus status;
			boolean orphan;
			boolean claimed;

			PaymentRow(PaymentStatus status, boolean orphan) {
				this.status = status;
				this.orphan = orphan;
			}
		}

		private final List<String> trace;
		private final Map<Long, Order> store = new HashMap<>();
		private final Map<Long, PaymentRow> paymentRows = new LinkedHashMap<>();
		private final Set<Long> rejectCompletion = new HashSet<>();

		FakeOrders(List<String> trace) {
			this.trace = trace;
		}

		void add(Order order) {
			store.put(order.id(), order);
		}

		void rejectCompletion(long orderId) {
			rejectCompletion.add(orderId);
		}

		void seedOrphan(long orderId) {
			store.putIfAbsent(orderId, order(orderId, 1L, OrderStatus.EXPIRED, null));
			paymentRows.put(orderId, new PaymentRow(PaymentStatus.STARTED, true));
		}

		void expireOrphanClaims() {
			paymentRows.values().forEach(row -> row.claimed = false);
		}

		Optional<PaymentStatus> paymentStatus(long orderId) {
			PaymentRow row = paymentRows.get(orderId);
			return row == null ? Optional.empty() : Optional.of(row.status);
		}

		boolean isClaimed(long orderId) {
			PaymentRow row = paymentRows.get(orderId);
			return row != null && row.claimed;
		}

		@Override
		public Order place(long customerId, long eventId, List<Long> seatIds, boolean admitted) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int sweep() {
			throw new UnsupportedOperationException();
		}

		@Override
		public Optional<Order> find(long customerId, long orderId) {
			trace.add("find:" + customerId + ":" + orderId);
			Order found = store.get(orderId);
			return found != null && found.customerId() == customerId ? Optional.of(found) : Optional.empty();
		}

		@Override
		public boolean startPayment(long customerId, long orderId) {
			trace.add("startPayment:" + customerId + ":" + orderId);
			Order found = store.get(orderId);
			if (found == null || found.customerId() != customerId) {
				throw new NotFoundException("no such order");
			}
			if (found.status() == OrderStatus.PAID) {
				return false;
			}
			if (found.status() != OrderStatus.PENDING) {
				throw new OrderNotPendingException();
			}
			PaymentRow payment = paymentRows.computeIfAbsent(orderId,
					id -> new PaymentRow(PaymentStatus.STARTED, false));
			if (payment.status == PaymentStatus.VOIDED) {
				throw new OrderNotPendingException();
			}
			return true;
		}

		@Override
		public boolean completePayment(long orderId) {
			trace.add("completePayment:" + orderId);
			Order found = store.get(orderId);
			if (found == null) {
				return false;
			}
			if (found.status() == OrderStatus.PAID) {
				return true;
			}
			PaymentRow payment = paymentRows.get(orderId);
			if (rejectCompletion.contains(orderId) || found.status() != OrderStatus.PENDING
					|| payment == null || payment.status == PaymentStatus.VOIDED) {
				return false;
			}
			store.put(orderId, new Order(found.id(), found.customerId(), found.eventId(), found.eventName(),
					OrderStatus.PAID, found.items(), found.expiresAt(), found.createdAt(), PAID_AT));
			payment.status = PaymentStatus.CAPTURED;
			return true;
		}

		@Override
		public void paymentVoided(long orderId) {
			trace.add("paymentVoided:" + orderId);
			PaymentRow payment = paymentRows.get(orderId);
			if (payment != null && payment.status != PaymentStatus.VOIDED) {
				payment.status = PaymentStatus.VOIDED;
				payment.claimed = false;
			}
		}

		@Override
		public List<Long> claimOrphanCharges() {
			trace.add("claimOrphanCharges");
			List<Long> claimed = new ArrayList<>();
			for (var entry : paymentRows.entrySet()) {
				long orderId = entry.getKey();
				PaymentRow payment = entry.getValue();
				Order found = store.get(orderId);
				if (payment.orphan && !payment.claimed && payment.status != PaymentStatus.VOIDED
						&& found != null && found.status() != OrderStatus.PAID) {
					payment.claimed = true;
					claimed.add(orderId);
				}
			}
			return claimed;
		}

		@Override
		public void cancel(long customerId, long orderId) {
			throw new UnsupportedOperationException();
		}
	}
}
