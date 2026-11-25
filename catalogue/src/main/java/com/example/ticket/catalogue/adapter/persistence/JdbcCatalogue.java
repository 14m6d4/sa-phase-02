package com.example.ticket.catalogue.adapter.persistence;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.catalogue.domain.CatalogueReader;
import com.example.ticket.catalogue.domain.EventDefinition;
import com.example.ticket.catalogue.domain.EventPage;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.EventSearch;
import com.example.ticket.catalogue.domain.EventView;
import com.example.ticket.catalogue.domain.SeatMapView;
import com.example.ticket.catalogue.domain.SeatStatus;
import com.example.ticket.catalogue.domain.SeatView;
import com.example.ticket.catalogue.domain.SeatZone;

public class JdbcCatalogue implements EventProjection, CatalogueReader {

	private static final String UPSERT_EVENT = """
			INSERT INTO event_definition (event_id, version, name, description, category, venue, city, starts_at,
			                              ends_at, status, max_seats_per_user, hold_duration_minutes, total_seats,
			                              gated)
			VALUES (:event, :version, :name, :description, :category, :venue, :city, :startsAt, :endsAt, :status,
			        :maxSeats, :holdDuration, :totalSeats, :gated)
			ON CONFLICT (event_id) DO UPDATE
			SET version = EXCLUDED.version, name = EXCLUDED.name, description = EXCLUDED.description,
			    category = EXCLUDED.category, venue = EXCLUDED.venue, city = EXCLUDED.city,
			    starts_at = EXCLUDED.starts_at, ends_at = EXCLUDED.ends_at, status = EXCLUDED.status,
			    max_seats_per_user = EXCLUDED.max_seats_per_user,
			    hold_duration_minutes = EXCLUDED.hold_duration_minutes, total_seats = EXCLUDED.total_seats,
			    gated = EXCLUDED.gated
			WHERE event_definition.version < EXCLUDED.version
			""";

	private static final String INSERT_ZONE = """
			INSERT INTO event_zone (event_id, zone_id, name, price) VALUES (:event, :zone, :name, :price)
			""";

	private static final int SEAT_BATCH = 500;

	private static final String EVENT_COLUMNS = """
			e.event_id, e.name, e.description, e.category, e.venue, e.city, e.starts_at, e.ends_at, e.status,
			e.max_seats_per_user, e.hold_duration_minutes, e.total_seats, e.gated
			""";

	private static final String EVENT_FILTER = """
			WHERE (CAST(:search AS text) IS NULL OR strpos(lower(e.name), lower(CAST(:search AS text))) > 0)
			  AND (CAST(:city AS text) IS NULL OR lower(e.city) = lower(CAST(:city AS text)))
			  AND (CAST(:startsAfter AS timestamptz) IS NULL OR e.starts_at > CAST(:startsAfter AS timestamptz))
			  AND (CAST(:startsBefore AS timestamptz) IS NULL OR e.starts_at < CAST(:startsBefore AS timestamptz))
			""";

	private static final String SELECT_EVENTS = "SELECT " + EVENT_COLUMNS + " FROM event_definition e "
			+ EVENT_FILTER + " ORDER BY e.starts_at, e.event_id LIMIT :size OFFSET :offset";

	private static final String COUNT_EVENTS = "SELECT count(*) FROM event_definition e " + EVENT_FILTER;

	private static final String SELECT_EVENT = "SELECT " + EVENT_COLUMNS + " FROM event_definition e "
			+ "WHERE e.event_id = :event";

	private static final String SELECT_EVENT_ZONES = """
			SELECT z.zone_id, z.name, z.price
			FROM event_definition e
			LEFT JOIN event_zone z ON z.event_id = e.event_id
			WHERE e.event_id = :event
			ORDER BY z.zone_id
			""";

	private static final String SELECT_SEATS = """
			SELECT s.zone_id, s.seat_id, s.row_index, s.seat_number,
			       CASE WHEN sp.state = 'SOLD' THEN 'SOLD'
			            WHEN sp.state = 'PENDING'
			                 AND (sp.claimed_until IS NULL OR sp.claimed_until > statement_timestamp())
			                THEN 'HELD'
			            ELSE 'AVAILABLE'
			       END AS status
			FROM event_seat s
			LEFT JOIN seat_projection sp ON sp.event_id = s.event_id AND sp.seat_id = s.seat_id
			WHERE s.event_id = :event
			ORDER BY s.zone_id, s.row_index, s.seat_number, s.seat_id
			""";

	private static final RowMapper<EventView> EVENT_VIEW = (rs, rowNum) -> new EventView(rs.getLong("event_id"),
			rs.getString("name"), rs.getString("description"), rs.getString("category"), rs.getString("venue"),
			rs.getString("city"), instant(rs, "starts_at"), instant(rs, "ends_at"),
			EventDefinition.Status.valueOf(rs.getString("status")), rs.getInt("max_seats_per_user"),
			rs.getInt("hold_duration_minutes"), rs.getInt("total_seats"), rs.getBoolean("gated"));

	private static final String RECORD_REVISION = """
			INSERT INTO projection_revision (event_id, event_version)
			VALUES (:event, :version)
			ON CONFLICT (event_id, event_version) DO NOTHING
			""";

	private static final String SELECT_REVISION = """
			SELECT coalesce(max(revision), 0) FROM projection_revision WHERE event_id = :event
			""";

	private final JdbcClient jdbc;

	private final TransactionTemplate read;

	private final TransactionTemplate write;

	private final boolean freshnessEnabled;

	public JdbcCatalogue(JdbcClient jdbc, PlatformTransactionManager transactions) {
		this(jdbc, transactions, false);
	}

	public JdbcCatalogue(JdbcClient jdbc, PlatformTransactionManager transactions, boolean freshnessEnabled) {
		this.jdbc = jdbc;
		this.read = new TransactionTemplate(transactions);
		this.read.setReadOnly(true);
		this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.write = new TransactionTemplate(transactions);
		this.freshnessEnabled = freshnessEnabled;
	}

	@Override
	public void apply(EventDefinition definition) {
		write.executeWithoutResult(status -> {
			int applied = jdbc.sql(UPSERT_EVENT)
				.param("event", definition.eventId())
				.param("version", definition.version())
				.param("name", definition.name())
				.param("description", definition.description(), Types.VARCHAR)
				.param("category", definition.category(), Types.VARCHAR)
				.param("venue", definition.venue())
				.param("city", definition.city(), Types.VARCHAR)
				.param("startsAt", timestamp(definition.startsAt()), Types.TIMESTAMP_WITH_TIMEZONE)
				.param("endsAt", timestamp(definition.endsAt()), Types.TIMESTAMP_WITH_TIMEZONE)
				.param("status", definition.status().name())
				.param("maxSeats", definition.maxSeatsPerUser())
				.param("holdDuration", definition.holdDurationMinutes())
				.param("totalSeats", definition.totalSeats())
				.param("gated", definition.gated())
				.update();
			if (applied == 0) {
				return;
			}
			jdbc.sql("DELETE FROM event_zone WHERE event_id = :event").param("event", definition.eventId()).update();
			for (var zone : definition.zones()) {
				jdbc.sql(INSERT_ZONE)
					.param("event", definition.eventId())
					.param("zone", zone.id())
					.param("name", zone.name())
					.param("price", zone.price())
					.update();
				insertSeats(definition.eventId(), zone.id(), zone.seats());
			}
			if (freshnessEnabled) {
				jdbc.sql(RECORD_REVISION)
					.param("event", definition.eventId())
					.param("version", definition.version())
					.update();
			}
		});
	}

	private void insertSeats(long eventId, long zoneId, List<EventDefinition.Seat> seats) {
		for (int start = 0; start < seats.size(); start += SEAT_BATCH) {
			int end = Math.min(start + SEAT_BATCH, seats.size());
			var sql = new StringBuilder(
					"INSERT INTO event_seat (event_id, seat_id, zone_id, row_index, seat_number) VALUES ");
			Map<String, Object> params = new HashMap<>();
			for (int i = start; i < end; i++) {
				if (i > start) {
					sql.append(',');
				}
				sql.append("(:e").append(i).append(",:s").append(i).append(",:z").append(i).append(",:r").append(i)
					.append(",:n").append(i).append(')');
				var seat = seats.get(i);
				params.put("e" + i, eventId);
				params.put("s" + i, seat.id());
				params.put("z" + i, zoneId);
				params.put("r" + i, seat.rowIndex());
				params.put("n" + i, seat.seatNumber());
			}
			jdbc.sql(sql.toString()).params(params).update();
		}
	}

	@Override
	public EventPage search(EventSearch search) {
		return read.execute(status -> {
			long total = bindFilters(jdbc.sql(COUNT_EVENTS), search).query(Long.class).single();
			var content = bindFilters(jdbc.sql(SELECT_EVENTS), search).param("size", search.size())
				.param("offset", (long) search.page() * search.size())
				.query(EVENT_VIEW)
				.list();
			int totalPages = total == 0 ? 0 : (int) ((total + search.size() - 1) / search.size());
			return new EventPage(content, total, totalPages, search.size(), search.page());
		});
	}

	@Override
	public Optional<EventView> event(long eventId) {
		return read.execute(status -> jdbc.sql(SELECT_EVENT)
			.param("event", eventId)
			.query(EVENT_VIEW)
			.list()
			.stream()
			.findFirst());
	}

	@Override
	public Optional<SeatMapView> seatMapView(long eventId) {
		return read.execute(status -> {
			var rows = jdbc.sql(SELECT_EVENT_ZONES)
				.param("event", eventId)
				.query((rs, rowNum) -> new ZoneRow(rs.getObject("zone_id", Long.class), rs.getString("name"),
						rs.getDouble("price")))
				.list();
			if (rows.isEmpty()) {
				return Optional.empty();
			}
			Long revision = freshnessEnabled ? currentRevision(eventId) : null;
			if (rows.size() == 1 && rows.getFirst().id() == null) {
				return Optional.of(new SeatMapView(List.of(), revision));
			}
			var seats = jdbc.sql(SELECT_SEATS)
				.param("event", eventId)
				.query((rs, rowNum) -> new SeatRow(rs.getLong("zone_id"), rs.getLong("seat_id"),
						rs.getInt("row_index"), rs.getInt("seat_number"), SeatStatus.valueOf(rs.getString("status"))))
				.list();
			var byZone = new LinkedHashMap<Long, List<SeatView>>();
			rows.forEach(zone -> byZone.put(zone.id(), new ArrayList<>()));
			seats.forEach(seat -> byZone.computeIfAbsent(seat.zoneId(), ignored -> new ArrayList<>())
				.add(new SeatView(seat.id(), seat.rowIndex(), seat.seatNumber(), seat.status())));
			var zones = rows.stream()
				.map(zone -> new SeatZone(zone.id(), zone.name(), zone.price(), byZone.get(zone.id())))
				.toList();
			return Optional.of(new SeatMapView(zones, revision));
		});
	}

	private long currentRevision(long eventId) {
		return jdbc.sql(SELECT_REVISION).param("event", eventId).query(Long.class).single();
	}

	private static JdbcClient.StatementSpec bindFilters(JdbcClient.StatementSpec spec, EventSearch search) {
		return spec.param("search", search.search(), Types.VARCHAR)
			.param("city", search.city(), Types.VARCHAR)
			.param("startsAfter", timestamp(search.startsAfter()), Types.TIMESTAMP_WITH_TIMEZONE)
			.param("startsBefore", timestamp(search.startsBefore()), Types.TIMESTAMP_WITH_TIMEZONE);
	}

	private static OffsetDateTime timestamp(Instant instant) {
		return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	private static Instant instant(java.sql.ResultSet rs, String column) {
		try {
			var value = rs.getObject(column, OffsetDateTime.class);
			return value == null ? null : value.toInstant();
		}
		catch (java.sql.SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	private record ZoneRow(Long id, String name, double price) {
	}

	private record SeatRow(long zoneId, long id, int rowIndex, int seatNumber, SeatStatus status) {
	}

}
