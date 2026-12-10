package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * #38: an Order for a Gated Event needs the Waiting Room's admission token for that Customer and Event. Which tokens
 * admit whom is the contract test of {@code AdmissionToken} in common-security (#108).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class GatedOrderTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	long gated;
	long seat;

	@BeforeEach
	void seed() {
		gated = newEvent(true);
		seat = newSeat(gated);
	}

	@Test
	void admittedCustomerPlacesTheOrder() {
		assertThat(order(1, gated, TestTokens.admission(1, gated))).hasStatus(201)
			.bodyJson().extractingPath("$.status").isEqualTo("PENDING");
	}

	@Test
	void noTokenIsForbiddenAndClaimsNothing() {
		assertThat(order(1, gated, null)).hasStatus(403);
		assertThat(claimedBy(seat)).isNull();
		assertThat(orders()).isZero();
	}

	@Test
	void eventThatIsNotGatedNeedsNoToken() {
		long open = newEvent(false);
		assertThat(order(1, open, null, newSeat(open))).hasStatus(201);
		long other = newEvent(false);
		assertThat(order(1, other, "not-a-token", newSeat(other))).hasStatus(201);
	}

	@Test
	void admittedDoubleClickStillGetsTheExistingOrderId() {
		String token = TestTokens.admission(1, gated);
		assertThat(order(1, gated, token)).hasStatus(201);
		assertThat(order(1, gated, null, newSeat(gated))).hasStatus(409).bodyJson().extractingPath("$.orderId")
			.isNotNull();
	}

	private MockMvcTester.MockMvcRequestBuilder order(long customer, long eventId, String admission) {
		return order(customer, eventId, admission, seat);
	}

	private MockMvcTester.MockMvcRequestBuilder order(long customer, long eventId, String admission, long seatId) {
		var request = mvc.post().uri("/api/v1/orders").header("Authorization", "Bearer " + TestTokens.access(customer))
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(eventId, seatId));
		return admission == null ? request : request.header("X-Admission-Token", admission);
	}

	private long newEvent(boolean isGated) {
		return jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap, gated)
				VALUES ('Gated', 'ON_SALE', now() + interval '1 day', 4, :gated) RETURNING id""")
			.param("gated", isGated).query(Long.class).single();
	}

	private long newSeat(long eventId) {
		return jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, gen_random_uuid()::text) RETURNING id")
			.param("e", eventId).query(Long.class).single();
	}

	private Long claimedBy(long seatId) {
		return jdbc.sql("SELECT order_id FROM seats WHERE id = :s").param("s", seatId)
			.query((rs, n) -> rs.getObject(1, Long.class)).list().getFirst();
	}

	private int orders() {
		return jdbc.sql("SELECT count(*) FROM orders WHERE event_id = :e").param("e", gated).query(Integer.class).single();
	}
}
