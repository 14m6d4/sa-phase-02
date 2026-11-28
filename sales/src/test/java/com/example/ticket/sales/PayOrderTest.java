package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.events.OrderStateChanged;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.Payments;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/** Pay and cancel through the API against FakeProvider; the orphan-charge voider's one pass called directly. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PayOrderTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Orders orders;

	@Autowired
	Payments payments;

	@Autowired
	CircuitBreaker breaker;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	DataSource dataSource;

	long event;
	long seatA;
	long seatB;

	@BeforeEach
	void seed() {
		FakeProvider.reset();
		breaker.reset();
		event = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Test', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
		seatA = newSeat("A1");
		seatB = newSeat("A2");
	}

	@Test
	void payingIssuesOneTicketPerSeatAndSellsTheSeats() {
		long order = orders.place(1, event, List.of(seatA, seatB), false).id();
		var body = assertThat(pay(1, order)).hasStatus(200).bodyJson();
		body.extractingPath("$.status").isEqualTo("PAID");
		body.extractingPath("$.totalAmount").isEqualTo(0.0);
		body.extractingPath("$.paidAt").isNotNull();
		body.extractingPath("$.items[*].id").asArray().containsExactly((int) seatA, (int) seatB);
		body.extractingPath("$.items[*].seatId").asArray().containsExactly((int) seatA, (int) seatB);
		body.extractingPath("$.items[*].zoneName").asArray().containsExactly("General Admission", "General Admission");
		body.extractingPath("$.items[*].rowLabel").asArray().containsExactly("A", "A");
		body.extractingPath("$.items[*].seatNumber").asArray().containsExactly(1, 2);
		body.extractingPath("$.items[*].unitPrice").asArray().containsExactly(0.0, 0.0);
		assertThat(FakeProvider.charges).containsEntry(order, "CAPTURED");
		assertThat(ticketSeats(order)).containsExactlyInAnyOrder(seatA, seatB);
		assertThat(paymentStatus(order)).isEqualTo("CAPTURED");
		assertThat(lastChange().status()).isEqualTo(OrderStateChanged.Status.PAID);
		assertThat(lastChange().seatIds()).containsExactlyInAnyOrder(seatA, seatB);
		// sold: no lapse frees it, and no other Customer can claim it
		jdbc.sql("UPDATE orders SET expires_at = now() - interval '1 hour' WHERE id = :o").param("o", order).update();
		assertThat(mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.valid(2))
			.contentType("application/json").content("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(event, seatA)))
			.hasStatus(409);
	}

	@Test
	void parallelPaysYieldOneChargeAndOneSetOfTickets() {
		long order = orders.place(1, event, List.of(seatA, seatB), false).id();
		FakeProvider.delayMillis = 100;
		var pays = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(() -> pay(1, order).exchange())).toList();
		pays.forEach(p -> assertThat(p.join()).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("PAID"));
		assertThat(FakeProvider.captures).hasValue(1);
		assertThat(ticketSeats(order)).containsExactlyInAnyOrder(seatA, seatB);
	}

	@Test
	void payingAPaidOrderAgainChargesNothingMore() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		assertThat(pay(1, order)).hasStatus(200);
		assertThat(pay(1, order)).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("PAID");
		assertThat(FakeProvider.captures).hasValue(1);
		assertThat(ticketSeats(order)).containsExactly(seatA);
	}

	@Test
	void chargeWhoseOrderCannotBecomePaidIsVoided() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		// the Admin cancels the Event while the provider is charging
		FakeProvider.onCharge = () -> jdbc.sql("UPDATE events SET status = 'CANCELLED' WHERE id = :e").param("e", event).update();
		assertThat(pay(1, order)).hasStatus(400);
		assertThat(FakeProvider.charges).containsEntry(order, "VOIDED");
		assertThat(paymentStatus(order)).isEqualTo("VOIDED");
		assertThat(ticketSeats(order)).isEmpty();
	}

	/** #83: the charge is voided either way; a payment row locked past lock_timeout is left for the voider to record. */
	@Test
	void voidedChargeWhosePaymentRowIsLockedStillAnswersNotPayable() throws Exception {
		long order = orders.place(1, event, List.of(seatA), false).id();
		try (var holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			FakeProvider.onCharge = () -> {
				jdbc.sql("UPDATE events SET status = 'CANCELLED' WHERE id = :e").param("e", event).update();
				try {
					holder.createStatement().execute("SELECT 1 FROM payments WHERE order_id = %d FOR UPDATE".formatted(order));
				}
				catch (SQLException e) {
					throw new IllegalStateException(e);
				}
			};
			assertThat(pay(1, order)).hasStatus(400);
			holder.rollback();
		}
		assertThat(FakeProvider.charges).containsEntry(order, "VOIDED");
		assertThat(paymentStatus(order)).isEqualTo("STARTED");
	}

	@Test
	void retryWithinGraceAfterACrashCompletesWithTheSameKey() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		// sales captured, then died before the Paid transaction; the Hold lapsed meanwhile
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", order).update();
		FakeProvider.charges.put(order, "CAPTURED");
		lapse(order, "1 second");
		assertThat(pay(1, order)).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("PAID");
		assertThat(FakeProvider.charges).containsEntry(order, "CAPTURED");
	}

	@Test
	void paymentCannotStartOnceTheHoldLapsed() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		lapse(order, "1 second");
		assertThat(pay(1, order)).hasStatus(400);
		assertThat(FakeProvider.charges).isEmpty();
	}

	@Test
	void anotherCustomersOrderIsNotFound() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		assertThat(pay(2, order)).hasStatus(404);
		assertThat(cancel(2, order)).hasStatus(404);
	}

	@Test
	void voiderVoidsChargesOfOrdersPastGraceThatAreNotPaid() {
		long orphan = orders.place(1, event, List.of(seatA), false).id();
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", orphan).update();
		FakeProvider.charges.put(orphan, "CAPTURED");
		lapse(orphan, "1 hour");
		long paid = orders.place(2, event, List.of(seatB), false).id();
		assertThat(pay(2, paid)).hasStatus(200);
		lapse(paid, "1 hour");

		payments.voidOrphanCharges();

		assertThat(FakeProvider.charges).containsEntry(orphan, "VOIDED").containsEntry(paid, "CAPTURED");
		assertThat(paymentStatus(orphan)).isEqualTo("VOIDED");
		assertThat(paymentStatus(paid)).isEqualTo("CAPTURED");
	}

	/** The provider is called outside any transaction: the payment is not locked, and a parallel pass skips it. */
	@Test
	void voiderHoldsNoLockWhileTheProviderWorks() {
		long orphan = orders.place(1, event, List.of(seatA), false).id();
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", orphan).update();
		lapse(orphan, "1 hour");
		var lockable = new AtomicBoolean();
		var parallelPass = new AtomicInteger(-1);
		FakeProvider.onVoid = () -> {
			FakeProvider.onVoid = () -> {
			};
			lockable.set(tx.execute(s -> jdbc.sql("SELECT order_id FROM payments WHERE order_id = :o FOR UPDATE NOWAIT")
				.param("o", orphan).query(Long.class).optional().isPresent()));
			parallelPass.set(payments.voidOrphanCharges());
		};

		assertThat(payments.voidOrphanCharges()).isEqualTo(1);

		assertThat(lockable).isTrue();
		assertThat(parallelPass).hasValue(0);
		assertThat(paymentStatus(orphan)).isEqualTo("VOIDED");
	}

	@Test
	void voiderLeavesChargesWithinGrace() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", order).update();
		lapse(order, "1 second");
		payments.voidOrphanCharges();
		assertThat(paymentStatus(order)).isEqualTo("STARTED");
	}

	/** A hanging stub times out; a slow one answers, but slowly enough to count against the breaker. */
	@ParameterizedTest
	@ValueSource(longs = { 10_000, 400 })
	void breakerOpensAndSalesAnswersWithinOneSecondWhenTheStubFails(long delayMillis) {
		FakeProvider.delayMillis = delayMillis;
		List<Long> orderIds = IntStream.rangeClosed(1, 6)
			.mapToObj(c -> orders.place(c, event, List.of(newSeat("B" + c)), false).id()).toList();
		for (int c = 1; c <= 5; c++) {
			assertWithinOneSecond(pay(c, orderIds.get(c - 1)));
		}
		assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
		assertThat(assertWithinOneSecond(pay(6, orderIds.get(5)))).hasStatus(503);
	}

	private MvcTestResult assertWithinOneSecond(MockMvcTester.MockMvcRequestBuilder request) {
		long start = System.nanoTime();
		var result = request.exchange();
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
		return result;
	}

	@Test
	void customerCancelsAPendingOrderAndFreesItsSeats() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		assertThat(cancel(1, order)).hasStatus(204);
		assertThat(jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", order).query(String.class).single())
			.isEqualTo("CANCELLED");
		assertThat(jdbc.sql("SELECT count(*) FROM seats WHERE id = :s AND order_id IS NULL").param("s", seatA)
			.query(Integer.class).single()).isEqualTo(1);
		assertThat(lastChange().status()).isEqualTo(OrderStateChanged.Status.CANCELLED);
		var cancelled = assertThat(read(1, order)).hasStatus(200).bodyJson();
		cancelled.extractingPath("$.status").isEqualTo("CANCELLED");
		cancelled.extractingPath("$.totalAmount").isEqualTo(0.0);
		cancelled.extractingPath("$.items").asArray().isEmpty();
		assertThat(cancel(1, order)).hasStatus(400);
	}

	@Test
	void cancelIsRefusedOnceAPaymentRowExists() {
		long order = orders.place(1, event, List.of(seatA), false).id();
		jdbc.sql("INSERT INTO payments (order_id, status) VALUES (:o, 'STARTED')").param("o", order).update();
		assertThat(cancel(1, order)).hasStatus(409);
		assertThat(jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", order).query(String.class).single())
			.isEqualTo("PENDING");
	}

	/** #23: cancel is refused once a payments row exists, so a cancel that wins leaves no payment behind. */
	@Test
	void cancelAndPaymentStartNeverBothWin() {
		for (int c = 1; c <= 60; c++) {
			long customer = c;
			long order = orders.place(customer, event, List.of(newSeat("R" + c)), false).id();
			var start = new CountDownLatch(1);
			var pay = CompletableFuture.supplyAsync(() -> await(start, () -> pay(customer, order).exchange()));
			var cancel = CompletableFuture.supplyAsync(() -> await(start, () -> cancel(customer, order).exchange()));
			start.countDown();
			pay.join();
			if (cancel.join().getResponse().getStatus() == 204) {
				assertThat(jdbc.sql("SELECT count(*) FROM payments WHERE order_id = :o").param("o", order)
					.query(Integer.class).single()).as("payments row of cancelled order %d", order).isZero();
			}
		}
	}

	private static <T> T await(CountDownLatch start, Supplier<T> call) {
		try {
			start.await();
		}
		catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
		return call.get();
	}

	private MockMvcTester.MockMvcRequestBuilder pay(long customer, long orderId) {
		return mvc.post().uri("/api/v1/orders/" + orderId + "/pay").header("Authorization", "Bearer " + TestTokens.valid(customer));
	}

	private MockMvcTester.MockMvcRequestBuilder cancel(long customer, long orderId) {
		return mvc.delete().uri("/api/v1/orders/" + orderId).header("Authorization", "Bearer " + TestTokens.valid(customer));
	}

	private MockMvcTester.MockMvcRequestBuilder read(long customer, long orderId) {
		return mvc.get().uri("/api/v1/orders/" + orderId).header("Authorization", "Bearer " + TestTokens.valid(customer));
	}

	/** Moves the Order's Hold into the past by the given interval, as the clock would. */
	private void lapse(long orderId, String ago) {
		jdbc.sql("UPDATE orders SET expires_at = now() - CAST(:ago AS interval) WHERE id = :o")
			.param("ago", ago).param("o", orderId).update();
		jdbc.sql("""
				UPDATE seats SET claimed_until = (SELECT expires_at FROM orders WHERE id = :o) + interval '30 seconds'
				WHERE order_id = :o AND claimed_until <> 'infinity'""").param("o", orderId).update();
	}

	private List<Long> ticketSeats(long orderId) {
		return jdbc.sql("SELECT seat_id FROM tickets WHERE order_id = :o AND status = 'VALID'").param("o", orderId)
			.query(Long.class).list();
	}

	private String paymentStatus(long orderId) {
		return jdbc.sql("SELECT status FROM payments WHERE order_id = :o").param("o", orderId).query(String.class).single();
	}

	private OrderStateChanged lastChange() {
		return OrderStateChanged.fromJson(jdbc.sql("SELECT payload FROM outbox WHERE event_id = :e ORDER BY id DESC LIMIT 1")
			.param("e", event).query(String.class).single());
	}

	private long newSeat(String label) {
		return jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, :l) RETURNING id")
			.param("e", event).param("l", label).query(Long.class).single();
	}
}
