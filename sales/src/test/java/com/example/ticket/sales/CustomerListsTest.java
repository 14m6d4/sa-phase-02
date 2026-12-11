package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.example.ticket.sales.domain.Orders;

/** GET /orders/my, /tickets/my and /tickets/{ticketId} (#122). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CustomerListsTest {

	private static final AtomicLong customers = new AtomicLong(900_000);

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Holds holds;

	@Autowired
	Orders orders;

	long customer;

	@BeforeEach
	void seed() {
		FakeProvider.reset();
		customer = customers.incrementAndGet();
	}

	@Test
	void ordersAreNewestFirstWithTheirStatusAsOfNow() {
		long event;
		long first = orders.place(customer, event = newEvent(), List.of(newSeat(event, "A1")), false).id();
		long second = orders.place(customer, event = newEvent(), List.of(newSeat(event, "A1")), false).id();
		orders.place(customer + 1_000_000, event = newEvent(), List.of(newSeat(event, "A1")), false);
		holds.lapse(first, Duration.ofSeconds(1));

		var all = assertThat(get(customer, "/api/v1/orders/my")).hasStatus(200).bodyJson();
		all.extractingPath("$.content[*].id").asArray().containsExactly((int) second, (int) first);
		all.extractingPath("$.content[*].status").asArray().containsExactly("PENDING", "EXPIRED");
		all.extractingPath("$.content[0].orderCode").asString().startsWith("TKR-");
		all.extractingPath("$.totalElements").isEqualTo(2);

		var expired = assertThat(get(customer, "/api/v1/orders/my?status=EXPIRED")).hasStatus(200).bodyJson();
		expired.extractingPath("$.content[*].id").asArray().containsExactly((int) first);

		var paged = assertThat(get(customer, "/api/v1/orders/my?page=1&size=1")).hasStatus(200).bodyJson();
		paged.extractingPath("$.content[*].id").asArray().containsExactly((int) first);
		paged.extractingPath("$.totalPages").isEqualTo(2);
		paged.extractingPath("$.number").isEqualTo(1);
		paged.extractingPath("$.size").isEqualTo(1);
	}

	@Test
	void paidOrderIssuesTicketsOnlyItsCustomerReads() {
		long event = newEvent();
		long seat = newSeat(event, "B7");
		long order = orders.place(customer, event, List.of(seat), false).id();
		assertThat(mvc.post().uri("/api/v1/orders/" + order + "/pay").header("Authorization", "Bearer " + TestTokens.access(customer)))
			.hasStatus(200);

		var mine = assertThat(get(customer, "/api/v1/tickets/my")).hasStatus(200).bodyJson();
		mine.extractingPath("$.totalElements").isEqualTo(1);
		mine.extractingPath("$.content[0].orderId").isEqualTo((int) order);
		mine.extractingPath("$.content[0].eventName").isEqualTo("Test");
		mine.extractingPath("$.content[0].rowLabel").isEqualTo("B");
		mine.extractingPath("$.content[0].seatNumber").isEqualTo(7);
		mine.extractingPath("$.content[0].status").isEqualTo("VALID");
		long ticket = jdbc.sql("SELECT id FROM tickets WHERE order_id = :o").param("o", order).query(Long.class).single();

		var one = assertThat(get(customer, "/api/v1/tickets/" + ticket)).hasStatus(200).bodyJson();
		one.extractingPath("$.ticketCode").asString().endsWith("-T" + ticket);
		assertThat(get(customer + 1_000_000, "/api/v1/tickets/" + ticket)).hasStatus(404);
		assertThat(get(customer, "/api/v1/tickets/my?eventId=" + (event + 1))).hasStatus(200).bodyJson()
			.extractingPath("$.totalElements").isEqualTo(0);
		assertThat(get(customer, "/api/v1/tickets/my?status=USED")).hasStatus(200).bodyJson()
			.extractingPath("$.totalElements").isEqualTo(0);
	}

	@Test
	void pagesAreBoundedAndFiltersChecked() {
		for (String path : List.of("/api/v1/orders/my", "/api/v1/tickets/my")) {
			assertThat(get(customer, path + "?size=0")).hasStatus(400);
			assertThat(get(customer, path + "?size=101")).hasStatus(400);
			assertThat(get(customer, path + "?page=-1")).hasStatus(400);
			assertThat(get(customer, path + "?status=BOGUS")).hasStatus(400);
			assertThat(mvc.get().uri(path)).hasStatus(401);
		}
	}

	private MockMvcTester.MockMvcRequestBuilder get(long customer, String uri) {
		return mvc.get().uri(uri).header("Authorization", "Bearer " + TestTokens.access(customer));
	}

	private long newEvent() {
		return jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Test', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
	}

	private long newSeat(long event, String label) {
		return jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, :l) RETURNING id")
			.param("e", event).param("l", label).query(Long.class).single();
	}
}
