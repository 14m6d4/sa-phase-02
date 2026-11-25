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

import com.example.ticket.catalogue.adapter.persistence.JdbcCatalogue;
import com.example.ticket.catalogue.adapter.persistence.JdbcOrderProjection;
import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.EventDefinition.Status;
import com.example.ticket.catalogue.domain.OrderChange;
import com.example.ticket.catalogue.domain.OrderProjection;
import com.example.ticket.catalogue.domain.SeatStatus;

class EventProjectionTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:18"));

	private static final JdbcClient jdbc;

	private static final JdbcCatalogue catalogue;

	private static final OrderProjection orders;

	static {
		POSTGRES.start();
		try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); Statement statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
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
		var transactions = new DataSourceTransactionManager(dataSource);
		catalogue = new JdbcCatalogue(jdbc, transactions);
		orders = new JdbcOrderProjection(jdbc, transactions);
	}

	@BeforeEach
	void clear() {
		jdbc.sql("TRUNCATE event_definition, event_zone, event_seat, seat_projection, order_projection").update();
	}

	@Test
	void appliesOnlyStrictlyNewerDefinitions() {
		catalogue.apply(event(7, 5, "Current", zone(1, "Floor", 10.0, seat(11, 1, 1))));
		catalogue.apply(event(7, 4, "Stale", List.of(zone(2, "Old", 5.0, seat(12, 1, 1)),
				zone(2, "Old duplicate", 5.0, seat(13, 1, 2)))));
		catalogue.apply(event(7, 5, "Duplicate", List.of(zone(3, "Duplicate", 6.0, seat(14, 1, 1)))));

		assertThat(eventRow(7)).isEqualTo(new EventRow(5, "Current"));
		assertThat(zoneIds(7)).containsExactly(1L);
		assertThat(seatIds(7)).containsExactly(11L);
	}

	@Test
	void replacesAllZonesAndSeatsWithANewerDefinition() {
		catalogue.apply(event(7, 5, "First", zone(1, "Floor", 10.0, seat(11, 1, 1), seat(12, 1, 2))));

		catalogue.apply(event(7, 6, "Second", zone(2, "Balcony", 20.0, seat(21, 2, 1))));

		assertThat(eventRow(7)).isEqualTo(new EventRow(6, "Second"));
		assertThat(zoneIds(7)).containsExactly(2L);
		assertThat(seatIds(7)).containsExactly(21L);
	}

	@Test
	void keepsOrderProjectionBeforeAndAfterTheEventDefinition() {
		var deadline = Instant.now().plusSeconds(3600);
		orders.apply(new OrderChange(7, 100, 700, OrderChange.Status.PENDING, List.of(11L), deadline));

		assertThat(catalogue.seatMap(7)).isEmpty();

		catalogue.apply(event(7, 1, "Late definition", zone(1, "Floor", 10.0, seat(11, 1, 1))));

		assertThat(catalogue.seatMap(7).orElseThrow()).singleElement()
			.satisfies(zone -> assertThat(zone.seats()).singleElement()
				.satisfies(seat -> assertThat(seat.status()).isEqualTo(SeatStatus.HELD)));
	}

	@Test
	void keepsSeatOwnershipAcrossDefinitionReplacement() {
		catalogue.apply(event(7, 1, "First", zone(1, "Floor", 10.0, seat(11, 1, 1))));
		orders.apply(new OrderChange(7, 100, 700, OrderChange.Status.PENDING, List.of(11L),
				Instant.now().plusSeconds(3600)));
		var before = seatProjectionRow(7, 11);

		catalogue.apply(event(7, 2, "Renamed", zone(1, "Renamed Floor", 12.0, seat(11, 1, 1))));

		assertThat(seatProjectionRow(7, 11)).isEqualTo(before);
		assertThat(catalogue.seatMap(7).orElseThrow()).singleElement().satisfies(zone -> {
			assertThat(zone.name()).isEqualTo("Renamed Floor");
			assertThat(zone.seats()).singleElement()
				.satisfies(seat -> assertThat(seat.status()).isEqualTo(SeatStatus.HELD));
		});
	}

	@Test
	void rollsBackANewerDefinitionWhenAnyZoneOrSeatFails() {
		catalogue.apply(event(7, 1, "Current", zone(1, "Floor", 10.0, seat(11, 1, 1))));
		var broken = event(7, 2, "Broken", List.of(zone(1, "A", 1.0, seat(12, 1, 1)),
				zone(1, "B", 2.0, seat(13, 1, 2))));

		assertThatThrownBy(() -> catalogue.apply(broken)).isInstanceOf(DataAccessException.class);

		assertThat(eventRow(7)).isEqualTo(new EventRow(1, "Current"));
		assertThat(zoneIds(7)).containsExactly(1L);
		assertThat(seatIds(7)).containsExactly(11L);
	}

	private static EventDefinition event(long eventId, long version, String name, EventDefinition.Zone... zones) {
		return event(eventId, version, name, List.of(zones));
	}

	private static EventDefinition event(long eventId, long version, String name,
			List<EventDefinition.Zone> zones) {
		var startsAt = Instant.parse("2026-05-01T10:00:00Z");
		return new EventDefinition(eventId, version, name, name + " description", "Music", "Venue", "Ha Noi",
				startsAt, startsAt.plusSeconds(7200), Status.ON_SALE, 4, 10, 1000, false, zones);
	}

	private static EventDefinition.Zone zone(long id, String name, double price, EventDefinition.Seat... seats) {
		return new EventDefinition.Zone(id, name, price, List.of(seats));
	}

	private static EventDefinition.Seat seat(long id, int rowIndex, int seatNumber) {
		return new EventDefinition.Seat(id, rowIndex, seatNumber);
	}

	private EventRow eventRow(long eventId) {
		return jdbc.sql("SELECT version, name FROM event_definition WHERE event_id = :id")
			.param("id", eventId)
			.query((rs, rowNum) -> new EventRow(rs.getLong("version"), rs.getString("name")))
			.single();
	}

	private List<Long> zoneIds(long eventId) {
		return jdbc.sql("SELECT zone_id FROM event_zone WHERE event_id = :id ORDER BY zone_id")
			.param("id", eventId)
			.query(Long.class)
			.list();
	}

	private List<Long> seatIds(long eventId) {
		return jdbc.sql("SELECT seat_id FROM event_seat WHERE event_id = :id ORDER BY seat_id")
			.param("id", eventId)
			.query(Long.class)
			.list();
	}

	private SeatProjectionRow seatProjectionRow(long eventId, long seatId) {
		return jdbc.sql("""
				SELECT state, order_id, claimed_until, version FROM seat_projection
				WHERE event_id = :event AND seat_id = :seat
				""")
			.param("event", eventId)
			.param("seat", seatId)
			.query((rs, rowNum) -> new SeatProjectionRow(rs.getString("state"),
					rs.getObject("order_id", Long.class), instant(rs, "claimed_until"), rs.getLong("version")))
			.single();
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		var value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

	private record EventRow(long version, String name) {
	}

	private record SeatProjectionRow(String state, Long orderId, Instant claimedUntil, long version) {
	}

}
