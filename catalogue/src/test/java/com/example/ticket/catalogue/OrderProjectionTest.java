package com.example.ticket.catalogue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.example.ticket.catalogue.adapter.persistence.JdbcOrderProjection;
import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderChange.Status;
import com.example.ticket.catalogue.domain.OrderProjection;

class OrderProjectionTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	private static final Instant DEADLINE = Instant.parse("2026-01-01T12:00:00.123456Z");

	private static final JdbcClient jdbc;

	private static final OrderProjection projection;

	static {
		POSTGRES.start();
		try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); Statement statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
			statement.execute("CREATE SCHEMA sales");
			statement.execute("CREATE TABLE sales.marker (id bigint)");
			statement.execute("INSERT INTO sales.marker VALUES (1)");
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
		String url = POSTGRES.getJdbcUrl();
		var dataSource = new DriverManagerDataSource(
				url + (url.contains("?") ? "&" : "?") + "currentSchema=catalogue", "catalogue", "catalogue");
		Flyway.configure()
			.dataSource(dataSource)
			.schemas("catalogue")
			.defaultSchema("catalogue")
			.locations("classpath:db/migration")
			.load()
			.migrate();
		jdbc = JdbcClient.create(dataSource);
		projection = new JdbcOrderProjection(jdbc, new DataSourceTransactionManager(dataSource));
	}

	@BeforeEach
	void clear() {
		jdbc.sql("TRUNCATE order_projection, seat_projection").update();
	}

	@Test
	void projectsPendingWithoutEventOrSeatDefinitions() {
		projection.apply(new OrderChange(7, 10, 100, Status.PENDING, List.of(1L, 2L), DEADLINE));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("PENDING", DEADLINE, 10));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 10));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 10));
		assertThat(jdbc.sql("""
				SELECT count(*) FROM information_schema.tables
				WHERE table_schema = 'sales' AND table_name IN ('events', 'seats')
				""").query(Long.class).single()).isZero();
	}

	@Test
	void storesALegacyPendingClaimWithoutADeadline() {
		projection.apply(new OrderChange(7, 10, 100, Status.PENDING, List.of(1L), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("PENDING", null, 10));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 100L, null, 10));
	}

	@Test
	void appliesDuplicateChangeIdempotently() {
		var change = new OrderChange(7, 10, 100, Status.PENDING, List.of(1L), DEADLINE);

		projection.apply(change);
		projection.apply(change);

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("PENDING", DEADLINE, 10));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 10));
		assertThat(count("order_projection")).isEqualTo(1);
		assertThat(count("seat_projection")).isEqualTo(1);
	}

	@Test
	void ignoresAStaleReleaseAfterANewerClaim() {
		projection.apply(pending(7, 10, 100, 1, DEADLINE));
		var later = DEADLINE.plusSeconds(60);
		projection.apply(pending(7, 20, 200, 1, later));

		projection.apply(new OrderChange(7, 15, 100, Status.EXPIRED, List.of(1L), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("EXPIRED", null, 15));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 200L, later, 20));
	}

	@Test
	void ignoresAnEqualVersionRelease() {
		projection.apply(pending(7, 10, 100, 1, DEADLINE));
		var later = DEADLINE.plusSeconds(60);
		projection.apply(pending(7, 20, 200, 1, later));

		projection.apply(new OrderChange(7, 20, 100, Status.EXPIRED, List.of(1L), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("EXPIRED", null, 20));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 200L, later, 20));
	}

	@Test
	void keepsAReleaseTombstoneUntilANewerClaim() {
		projection.apply(new OrderChange(7, 50, 100, Status.EXPIRED, List.of(1L), null));

		projection.apply(pending(7, 40, 100, 1, DEADLINE));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("EXPIRED", null, 50));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("AVAILABLE", null, null, 50));

		var later = DEADLINE.plusSeconds(60);
		projection.apply(pending(7, 60, 200, 1, later));

		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 200L, later, 60));
	}

	@Test
	void appliesALowerVersionOnAnotherSeat() {
		projection.apply(pending(7, 100, 100, 1, DEADLINE));
		var later = DEADLINE.plusSeconds(60);

		projection.apply(pending(7, 10, 200, 2, later));

		assertThat(orderRow(7, 200)).isEqualTo(new OrderRow("PENDING", later, 10));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 100));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("PENDING", 200L, later, 10));
	}

	@Test
	void appliesAnOlderOrderWithoutSuppressingItsSeats() {
		projection.apply(new OrderChange(7, 100, 100, Status.PAID, List.of(1L), null));
		projection.apply(pending(7, 10, 200, 2, DEADLINE));

		assertThat(orderRow(7, 200)).isEqualTo(new OrderRow("PENDING", DEADLINE, 10));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("PENDING", 200L, DEADLINE, 10));

		projection.apply(new OrderChange(7, 11, 200, Status.EXPIRED, List.of(2L), null));

		assertThat(orderRow(7, 200)).isEqualTo(new OrderRow("EXPIRED", null, 11));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("AVAILABLE", null, null, 11));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("SOLD", 100L, null, 100));
	}

	@Test
	void updatesOnlyTheOrderWhenATerminalChangeReleasesNoSeats() {
		projection.apply(new OrderChange(7, 100, 300, Status.PAID, List.of(3L), null));
		projection.apply(new OrderChange(7, 10, 100, Status.PENDING, List.of(1L, 2L), DEADLINE));

		projection.apply(new OrderChange(7, 11, 100, Status.EXPIRED, List.of(), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("EXPIRED", null, 11));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 10));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("PENDING", 100L, DEADLINE, 10));
		assertThat(seatRow(7, 3)).isEqualTo(new SeatRow("SOLD", 300L, null, 100));
	}

	@Test
	void clearsOnlyTheSeatsATerminalChangeLists() {
		projection.apply(new OrderChange(7, 100, 300, Status.PAID, List.of(3L), null));
		projection.apply(new OrderChange(7, 10, 100, Status.PENDING, List.of(1L, 2L), DEADLINE));
		var later = DEADLINE.plusSeconds(60);
		projection.apply(pending(7, 20, 200, 2, later));

		projection.apply(new OrderChange(7, 11, 100, Status.CANCELLED, List.of(1L), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("CANCELLED", null, 11));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("AVAILABLE", null, null, 11));
		assertThat(seatRow(7, 2)).isEqualTo(new SeatRow("PENDING", 200L, later, 20));
		assertThat(seatRow(7, 3)).isEqualTo(new SeatRow("SOLD", 300L, null, 100));
	}

	@Test
	void marksPaidSeatsSold() {
		projection.apply(pending(7, 10, 100, 1, DEADLINE));

		projection.apply(new OrderChange(7, 11, 100, Status.PAID, List.of(1L), null));

		assertThat(orderRow(7, 100)).isEqualTo(new OrderRow("PAID", null, 11));
		assertThat(seatRow(7, 1)).isEqualTo(new SeatRow("SOLD", 100L, null, 11));
	}

	@Test
	void rollsBackEverythingWhenASeatWriteFails() {
		jdbc.sql("""
				CREATE FUNCTION seat_write_failure() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
				    IF NEW.seat_id = 2 THEN RAISE EXCEPTION 'seat write failure'; END IF;
				    RETURN NEW;
				END $$
				""").update();
		jdbc.sql("""
				CREATE TRIGGER seat_write_failure BEFORE INSERT OR UPDATE ON seat_projection
				FOR EACH ROW EXECUTE FUNCTION seat_write_failure()
				""").update();
		try {
			assertThatThrownBy(
					() -> projection.apply(new OrderChange(7, 10, 100, Status.PENDING, List.of(1L, 2L), DEADLINE)))
				.isInstanceOf(DataAccessException.class);

			assertThat(count("order_projection")).isZero();
			assertThat(count("seat_projection")).isZero();
		}
		finally {
			jdbc.sql("DROP TRIGGER seat_write_failure ON seat_projection").update();
			jdbc.sql("DROP FUNCTION seat_write_failure()").update();
		}
	}

	@Test
	void appliesTheProductionMigrationAsTheCatalogueRole() {
		assertThat(jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success").query(Long.class).single())
			.isEqualTo(4);
		assertThat(jdbc.sql("""
				SELECT tableowner FROM pg_tables
				WHERE schemaname = 'catalogue'
				  AND tablename IN ('order_projection', 'seat_projection', 'event_definition', 'event_zone',
				                    'event_seat', 'projection_revision')
				""").query(String.class).list()).containsOnly("catalogue");
	}

	@Test
	void catalogueRoleHasNoAccessToTheSalesSchema() {
		assertThatThrownBy(() -> jdbc.sql("SELECT count(*) FROM sales.marker").query(Long.class).single())
			.isInstanceOf(DataAccessException.class)
			.hasStackTraceContaining("permission denied for schema sales");
	}

	private static OrderChange pending(long eventId, long version, long orderId, long seatId, Instant claimedUntil) {
		return new OrderChange(eventId, version, orderId, Status.PENDING, List.of(seatId), claimedUntil);
	}

	private OrderRow orderRow(long eventId, long orderId) {
		return jdbc.sql("""
				SELECT status, claimed_until, version FROM order_projection
				WHERE event_id = :event AND order_id = :order
				""")
			.param("event", eventId)
			.param("order", orderId)
			.query((rs, rowNum) -> new OrderRow(rs.getString("status"), instant(rs, "claimed_until"), rs.getLong("version")))
			.single();
	}

	private SeatRow seatRow(long eventId, long seatId) {
		return jdbc.sql("""
				SELECT state, order_id, claimed_until, version FROM seat_projection
				WHERE event_id = :event AND seat_id = :seat
				""")
			.param("event", eventId)
			.param("seat", seatId)
			.query((rs, rowNum) -> new SeatRow(rs.getString("state"), rs.getObject("order_id", Long.class),
					instant(rs, "claimed_until"), rs.getLong("version")))
			.single();
	}

	private long count(String table) {
		return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		var value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

	private record OrderRow(String status, Instant claimedUntil, long version) {
	}

	private record SeatRow(String state, Long orderId, Instant claimedUntil, long version) {
	}

}
