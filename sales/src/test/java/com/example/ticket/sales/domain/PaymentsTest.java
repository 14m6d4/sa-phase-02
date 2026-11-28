package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
		provider = new InMemoryPaymentProvider();
		provider.onCharge(id -> trace.add("charge:" + id));
		provider.onVoid(id -> trace.add("voidCharge:" + id));
		payments = new Payments(orders, provider);
	}

	@Test
	void chargeSucceedsAndCompletePaymentReturnsTrueMarksOrderPaid() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));

		Order paid = payments.pay(1L, 10L);

		assertThat(paid.id()).isEqualTo(10L);
		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(paid.paidAt()).isEqualTo(PAID_AT);
		assertThat(provider.chargeCalls()).containsExactly(10L);
		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.paymentVoidedCalls).isEmpty();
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
		assertThat(orders.paymentVoidedCalls).containsExactly(10L);
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10",
				"voidCharge:10", "paymentVoided:10");
	}

	@Test
	void startPaymentFalseForAlreadyPaidOrderReturnsPaidOrderWithoutCallingProvider() {
		Order existing = order(10L, 1L, OrderStatus.PAID, PAID_AT);
		orders.add(existing);

		Order result = payments.pay(1L, 10L);

		assertThat(result).isEqualTo(existing);
		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.completePaymentCalls).isEmpty();
		assertThat(orders.paymentVoidedCalls).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "find:1:10");
	}

	@Test
	void startPaymentFailureDoesNotCallProvider() {
		orders.add(order(10L, 1L, OrderStatus.EXPIRED, null));

		assertThatThrownBy(() -> payments.pay(1L, 999L)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(2L, 10L)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(OrderNotPendingException.class);

		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.completePaymentCalls).isEmpty();
		assertThat(orders.paymentVoidedCalls).isEmpty();
	}

	@Test
	void chargeUnavailablePropagatesWithoutCompletingOrVoiding() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		provider.failChargeFor(10L);

		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(PaymentUnavailableException.class);

		assertThat(provider.chargeCalls()).containsExactly(10L);
		assertThat(provider.charges()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.completePaymentCalls).isEmpty();
		assertThat(orders.paymentVoidedCalls).isEmpty();
	}

	@Test
	void voidUnavailableAfterRejectedCompletionPropagatesWithoutRecordingVoid() {
		orders.add(order(10L, 1L, OrderStatus.PENDING, null));
		orders.rejectCompletion(10L);
		provider.failVoidFor(10L);

		assertThatThrownBy(() -> payments.pay(1L, 10L)).isInstanceOf(PaymentUnavailableException.class);

		assertThat(provider.status(10L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).containsExactly(10L);
		assertThat(orders.paymentVoidedCalls).isEmpty();
		assertThat(trace).containsExactly("startPayment:1:10", "charge:10", "completePayment:10", "voidCharge:10");
	}

	@Test
	void voidOrphanChargesVoidsEachClaimedChargeAndRecordsIt() {
		provider.seedCaptured(101L);
		provider.seedCaptured(102L);
		// 103 was never captured at the provider (e.g. crashed before the call): voiding an uncharged key is a no-op
		orders.claimOrphans(101L, 102L, 103L);

		int voided = payments.voidOrphanCharges();

		assertThat(voided).isEqualTo(3);
		assertThat(provider.voidCalls()).containsExactly(101L, 102L, 103L);
		assertThat(provider.status(101L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(102L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(103L)).contains(ChargeStatus.VOIDED);
		assertThat(orders.paymentVoidedCalls).containsExactly(101L, 102L, 103L);
		assertThat(trace).containsExactly("claimOrphanCharges", "voidCharge:101", "paymentVoided:101",
				"voidCharge:102", "paymentVoided:102", "voidCharge:103", "paymentVoided:103");
	}

	@Test
	void voidOrphanChargesStopsAtFirstUnavailableAndLeavesRemainingClaimed() {
		provider.seedCaptured(101L);
		provider.seedCaptured(102L);
		provider.seedCaptured(103L);
		provider.failVoidFor(102L);
		orders.claimOrphans(101L, 102L, 103L);

		int voided = payments.voidOrphanCharges();

		assertThat(voided).isEqualTo(1);
		assertThat(provider.voidCalls()).containsExactly(101L, 102L);
		assertThat(provider.status(101L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.status(102L)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.status(103L)).contains(ChargeStatus.CAPTURED);
		assertThat(orders.paymentVoidedCalls).containsExactly(101L);
		assertThat(trace).containsExactly("claimOrphanCharges", "voidCharge:101", "paymentVoided:101",
				"voidCharge:102");
	}

	@Test
	void voidOrphanChargesWithNoClaimedOrphansReturnsZeroWithoutCallingProvider() {
		int voided = payments.voidOrphanCharges();

		assertThat(voided).isZero();
		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(orders.paymentVoidedCalls).isEmpty();
	}

	@Test
	void inMemoryProviderTreatsRepeatedChargesAndUnchargedVoidsAsIdempotent() {
		provider.charge(50L);
		provider.charge(50L);
		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(50L)).contains(ChargeStatus.CAPTURED);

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

		private final List<String> trace;
		private final Map<Long, Order> store = new HashMap<>();
		private final Set<Long> rejectCompletion = new HashSet<>();
		private final List<Long> completePaymentCalls = new ArrayList<>();
		private final List<Long> paymentVoidedCalls = new ArrayList<>();
		private List<Long> claimedOrphans = List.of();

		FakeOrders(List<String> trace) {
			this.trace = trace;
		}

		void add(Order order) {
			store.put(order.id(), order);
		}

		void rejectCompletion(long orderId) {
			rejectCompletion.add(orderId);
		}

		void claimOrphans(Long... orderIds) {
			claimedOrphans = List.of(orderIds);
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
			return true;
		}

		@Override
		public boolean completePayment(long orderId) {
			trace.add("completePayment:" + orderId);
			completePaymentCalls.add(orderId);
			if (rejectCompletion.contains(orderId)) {
				return false;
			}
			Order found = store.get(orderId);
			if (found == null || found.status() != OrderStatus.PENDING) {
				return false;
			}
			store.put(orderId, new Order(found.id(), found.customerId(), found.eventId(), found.eventName(),
					OrderStatus.PAID, found.items(), found.expiresAt(), found.createdAt(), PAID_AT));
			return true;
		}

		@Override
		public void paymentVoided(long orderId) {
			trace.add("paymentVoided:" + orderId);
			paymentVoidedCalls.add(orderId);
		}

		@Override
		public List<Long> claimOrphanCharges() {
			trace.add("claimOrphanCharges");
			return claimedOrphans;
		}

		@Override
		public void cancel(long customerId, long orderId) {
			throw new UnsupportedOperationException();
		}
	}
}
