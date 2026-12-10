package com.example.ticket.sales.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.example.ticket.sales.Holds;
import com.example.ticket.sales.TestcontainersConfiguration;
import com.example.ticket.sales.domain.InMemoryPaymentProvider.ChargeStatus;

/**
 * {@link Payments} through its interface against the real {@link Orders} on PostgreSQL, with the in-memory
 * {@link PaymentProvider} at the provider seam (#109). The scheduled voider and sweeper are silenced (a mock
 * {@link Payments}, a stubbed {@code sweep}) so they do not race the test for its Orders; the Payments under test is
 * built here.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PaymentsTest {

	@MockitoBean
	Payments scheduled;

	@MockitoSpyBean
	Orders orders;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Holds holds;

	private InMemoryPaymentProvider provider;
	private Payments payments;
	private long event;

	@BeforeEach
	void seed() {
		doReturn(0).when(orders).sweep();
		provider = new InMemoryPaymentProvider();
		payments = new Payments(orders, provider);
		event = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Test', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
	}

	@Test
	void chargeSucceedsAndOrderBecomesPaid() {
		long order = placeFor(1);

		Order paid = payments.pay(1, order);

		assertThat(paid.id()).isEqualTo(order);
		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(paid.paidAt()).isNotNull();
		assertThat(paymentStatus(order)).isEqualTo("CAPTURED");
		assertThat(provider.chargeCalls()).containsExactly(order);
		assertThat(provider.status(order)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
	}

	@Test
	void chargeIsVoidedWhenTheOrderCanNoLongerBecomePaid() {
		long order = placeFor(1);
		// the Admin cancels the Event while the provider is charging
		provider.onCharge(id -> jdbc.sql("UPDATE events SET status = 'CANCELLED' WHERE id = :e").param("e", event).update());

		assertThatThrownBy(() -> payments.pay(1, order)).isInstanceOf(OrderNotPendingException.class)
			.hasMessage("the order can no longer be paid; the charge was voided");

		assertThat(provider.status(order)).contains(ChargeStatus.VOIDED);
		assertThat(paymentStatus(order)).isEqualTo("VOIDED");
		// a later attempt fails before charging
		assertThatThrownBy(() -> payments.pay(1, order)).isInstanceOf(OrderNotPendingException.class);
		assertThat(provider.chargeCalls()).containsExactly(order);
	}

	@Test
	void alreadyPaidOrderAnswersWithoutACharge() {
		long order = placeFor(1);
		payments.pay(1, order);
		provider = new InMemoryPaymentProvider();
		payments = new Payments(orders, provider);

		assertThat(payments.pay(1, order).status()).isEqualTo(OrderStatus.PAID);

		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
	}

	@Test
	void parallelCompletionDuringTheChargeNeedsNoVoid() {
		long order = placeFor(1);
		provider.onCharge(orders::completePayment);

		Order paid = payments.pay(1, order);

		assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
		assertThat(paymentStatus(order)).isEqualTo("CAPTURED");
		assertThat(provider.status(order)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
	}

	@Test
	void retryAfterAPriorCaptureChargesOnce() {
		long order = placeFor(1);
		provider.seedCaptured(order);

		assertThat(payments.pay(1, order).status()).isEqualTo(OrderStatus.PAID);

		assertThat(provider.captureCount()).isEqualTo(1);
		assertThat(provider.status(order)).contains(ChargeStatus.CAPTURED);
		assertThat(provider.voidCalls()).isEmpty();
	}

	@Test
	void failuresBeforeTheChargeCallNoProvider() {
		long lapsed = placeFor(1);
		holds.lapse(lapsed, "1 second");

		assertThatThrownBy(() -> payments.pay(1, 999_999L)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(2, lapsed)).isInstanceOf(NotFoundException.class);
		assertThatThrownBy(() -> payments.pay(1, lapsed)).isInstanceOf(OrderNotPendingException.class);

		assertThat(provider.chargeCalls()).isEmpty();
		assertThat(provider.voidCalls()).isEmpty();
		assertThat(jdbc.sql("SELECT count(*) FROM payments WHERE order_id = :o").param("o", lapsed)
			.query(Integer.class).single()).isZero();
	}

	/** The claim returns the Orphan charges in no promised order: the first void succeeds, every later one fails. */
	@Test
	void orphanVoiderStopsAtTheFirstProviderFailure() {
		List<Long> all = List.of(orphan(1), orphan(2), orphan(3));
		provider.onVoid(done -> all.stream().filter(id -> id != done).forEach(provider::failVoidFor));

		assertThat(payments.voidOrphanCharges()).isEqualTo(1);

		List<Long> calls = provider.voidCalls();
		assertThat(calls).hasSize(2).isSubsetOf(all);
		assertThat(provider.status(calls.get(0))).contains(ChargeStatus.VOIDED);
		assertThat(paymentStatus(calls.get(0))).isEqualTo("VOIDED");
		all.stream().filter(id -> !id.equals(calls.get(0))).forEach(id -> {
			assertThat(provider.status(id)).contains(ChargeStatus.CAPTURED);
			assertThat(paymentStatus(id)).isEqualTo("STARTED");
		});
		// the rest stay leased, so an immediate second pass finds nothing
		assertThat(payments.voidOrphanCharges()).isZero();
		assertThat(provider.voidCalls()).isEqualTo(calls);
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
		provider.charge(60L);
		assertThat(provider.status(60L)).contains(ChargeStatus.VOIDED);
		assertThat(provider.captureCount()).isEqualTo(1);
	}

	/** A Pending Order of its own Customer, with one fresh Seat. */
	private long placeFor(long customer) {
		long seat = jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, :l) RETURNING id")
			.param("e", event).param("l", "S" + customer + "-" + System.nanoTime()).query(Long.class).single();
		return orders.place(customer, event, List.of(seat), false).id();
	}

	/** An Order past its Grace whose started payment was captured at the provider. */
	private long orphan(long customer) {
		long order = placeFor(customer);
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", order).update();
		provider.seedCaptured(order);
		holds.lapse(order, "1 hour");
		return order;
	}

	private String paymentStatus(long orderId) {
		return jdbc.sql("SELECT status FROM payments WHERE order_id = :o").param("o", orderId).query(String.class).single();
	}
}
