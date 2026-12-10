package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.sales.domain.Event;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.Events.NewEvent;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.Payments;

class OutboxCommitTimestampTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"))
		.withCommand("postgres", "-c", "track_commit_timestamp=on");

	static {
		POSTGRES.start();
		try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); var statement = admin.createStatement()) {
			statement.execute("CREATE ROLE sales LOGIN PASSWORD 'sales'");
			statement.execute("CREATE SCHEMA sales AUTHORIZATION sales");
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.password", () -> "sales");
		registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> TestTokens.accessJwksUri);
		registry.add("sales.payment.url", () -> FakeProvider.url);
	}

	private static Event seedEvent(Events events) {
		Instant startsAt = Instant.parse("2099-01-01T19:00:00Z");
		Event created = events.create(new NewEvent("Freshness", "Desc", "Music", "Hall", "Ha Noi", startsAt,
				startsAt.plusSeconds(7200), 4, 10, false, 2));
		return events.changeStatus(created.id(), EventStatus.ON_SALE);
	}

	@Nested
	@SpringBootTest(properties = { "management.server.port=0", "management.tracing.export.otlp.enabled=false" })
	class DisabledByDefault {

		@Autowired
		Events events;

		@Autowired
		Orders orders;

		@Autowired
		JdbcClient jdbc;

		@Test
		void leavesSourceXidNullWhenFreshnessAttributionIsDisabled() {
			Event event = seedEvent(events);
			long seatId = jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id LIMIT 1")
				.param("e", event.id())
				.query(Long.class)
				.single();
			orders.place(1L, event.id(), List.of(seatId), false);

			int attributed = jdbc.sql("SELECT count(*) FROM outbox WHERE event_id = :e AND source_xid IS NOT NULL")
				.param("e", event.id())
				.query(Integer.class)
				.single();
			assertThat(attributed).isZero();
		}
	}

	@Nested
	@SpringBootTest(properties = { "sales.freshness.enabled=true", "management.server.port=0",
			"management.tracing.export.otlp.enabled=false" })
	class Enabled {

		@Autowired
		Events events;

		@Autowired
		Orders orders;

		@Autowired
		Payments payments;

		@Autowired
		JdbcClient jdbc;

		@BeforeEach
		void resetProvider() {
			FakeProvider.reset();
		}

		@Test
		void recordsSourceXidResolvableViaCommitTimestamp() {
			Instant before = dbClock();
			Event event = seedEvent(events);
			long seatId = jdbc.sql("SELECT id FROM seats WHERE event_id = :e ORDER BY id LIMIT 1")
				.param("e", event.id())
				.query(Long.class)
				.single();
			long orderId = orders.place(1L, event.id(), List.of(seatId), false).id();
			payments.pay(1L, orderId);
			Instant after = dbClock();

			List<CommitRow> rows = jdbc.sql("""
					SELECT source_xid::text AS xid, pg_xact_commit_timestamp(source_xid::xid) AS commit_at
					FROM outbox
					WHERE event_id = :e
					ORDER BY id
					""")
				.param("e", event.id())
				.query((rs, rowNum) -> new CommitRow(rs.getString("xid"),
						rs.getObject("commit_at", OffsetDateTime.class)))
				.list();

			assertThat(rows).hasSize(4);
			assertThat(rows).allSatisfy(row -> {
				assertThat(row.xid()).isNotBlank();
				assertThat(row.commitAt()).isNotNull();
				Instant commitInstant = row.commitAt().toInstant();
				assertThat(commitInstant).isBetween(before, after);
			});
		}

		private Instant dbClock() {
			return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
		}

		private record CommitRow(String xid, OffsetDateTime commitAt) {
		}
	}
}
