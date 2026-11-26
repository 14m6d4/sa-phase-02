package com.example.ticket.sales.adapter.persistence;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.sales.domain.Event;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.NotFoundException;

@Repository
class JdbcEvents implements Events {

	private static final int MAX_SNAPSHOT_BYTES = 12 * 1024 * 1024;

	private static final String GENERAL_ADMISSION = "General Admission";

	private static final String ADMIN_EVENT_FILTER = """
			WHERE (CAST(:search AS text) IS NULL OR strpos(lower(e.name), lower(CAST(:search AS text))) > 0)
			  AND (CAST(:status AS text) IS NULL OR e.status = CAST(:status AS text))
			""";

	private static final String COUNT_EVENTS = "SELECT count(*) FROM events e " + ADMIN_EVENT_FILTER;

	private static final String LIST_EVENTS = """
			SELECT e.id, e.name, e.description, e.category, e.venue, e.city, e.status, e.starts_at, e.ends_at,
			       e.seat_cap, e.hold_minutes, e.gated,
			       (SELECT count(*) FROM seats s WHERE s.event_id = e.id) AS total_seats
			FROM events e
			""" + ADMIN_EVENT_FILTER + " ORDER BY e.starts_at, e.id LIMIT :size OFFSET :offset";

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final TransactionTemplate read;

	private final OutboxWriter outbox;

	JdbcEvents(JdbcClient jdbc, PlatformTransactionManager transactions, OutboxWriter outbox) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.read = new TransactionTemplate(transactions);
		this.read.setReadOnly(true);
		this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.outbox = outbox;
	}

	@Override
	public Event create(NewEvent r) {
		return tx.execute(s -> {
			long id = jdbc.sql("""
					INSERT INTO events (name, description, category, venue, city, status, starts_at, ends_at,
					                    seat_cap, hold_minutes, gated)
					VALUES (:name, :description, :category, :venue, :city, 'UPCOMING', :startsAt, :endsAt,
					        :cap, :hold, :gated) RETURNING id""")
				.param("name", r.name())
				.param("description", r.description(), Types.VARCHAR)
				.param("category", r.category(), Types.VARCHAR)
				.param("venue", r.venue(), Types.VARCHAR)
				.param("city", r.city(), Types.VARCHAR)
				.param("startsAt", r.startsAt().atOffset(ZoneOffset.UTC))
				.param("endsAt", r.endsAt().atOffset(ZoneOffset.UTC))
				.param("cap", r.seatCap())
				.param("hold", r.holdMinutes())
				.param("gated", r.gated())
				.query(Long.class)
				.single();
			jdbc.sql("INSERT INTO seats (event_id, label) SELECT :id, n::text FROM generate_series(1, :total) n")
				.param("id", id)
				.param("total", r.totalSeats())
				.update();
			Event event = find(id);
			publish(snapshot(event));
			return event;
		});
	}

	@Override
	public Event changeStatus(long id, EventStatus to) {
		return tx.execute(s -> {
			jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
			// FOR NO KEY UPDATE serialises admin status changes without blocking the FOR KEY SHARE
			// locks that Order inserts take on the Event row.
			Changed changed = jdbc.sql("""
					WITH current AS (
					    SELECT id, name, description, category, venue, city, status, starts_at, ends_at,
					           seat_cap, hold_minutes, gated,
					           (SELECT count(*) FROM seats WHERE event_id = events.id) AS total_seats
					    FROM events WHERE id = :id
					    FOR NO KEY UPDATE
					), changed AS (
					    UPDATE events SET status = :to
					    FROM current
					    WHERE events.id = current.id AND current.status = ANY(:from) AND current.status <> :to
					    RETURNING events.id
					)
					SELECT current.*, EXISTS (SELECT 1 FROM changed) AS changed
					FROM current
					""")
				.param("to", to.name())
				.param("id", id)
				.param("from", to.reachableFrom().stream().map(Enum::name).toArray(String[]::new))
				.query(JdbcEvents::changed)
				.optional()
				.orElseThrow(() -> new NotFoundException("no such event"));
			Event event = changed.event();
			if (!changed.changed()) {
				if (event.status() != to) {
					throw new IllegalArgumentException("cannot change an event from %s to %s".formatted(event.status(), to));
				}
				return event;
			}
			Event updated = new Event(event.id(), event.name(), event.description(), event.category(), event.venue(),
					event.city(), to, event.startsAt(), event.endsAt(), event.seatCap(), event.holdMinutes(), event.gated(),
					event.totalSeats());
			if (updated.venue() != null && updated.endsAt() != null) {
				publish(snapshot(updated));
			}
			return updated;
		});
	}

	@Override
	public EventPage list(EventQuery query) {
		return read.execute(s -> {
			String status = query.status() == null ? null : query.status().name();
			long total = jdbc.sql(COUNT_EVENTS)
				.param("search", query.search(), Types.VARCHAR)
				.param("status", status, Types.VARCHAR)
				.query(Long.class)
				.single();
			List<Event> content = jdbc.sql(LIST_EVENTS)
				.param("search", query.search(), Types.VARCHAR)
				.param("status", status, Types.VARCHAR)
				.param("size", query.size())
				.param("offset", (long) query.page() * query.size())
				.query(JdbcEvents::event)
				.list();
			int totalPages = total == 0 ? 0 : (int) ((total + query.size() - 1) / query.size());
			return new EventPage(content, total, totalPages, query.size(), query.page());
		});
	}

	private Event find(long id) {
		return jdbc.sql("""
				SELECT id, name, description, category, venue, city, status, starts_at, ends_at, seat_cap, hold_minutes,
				       gated, (SELECT count(*) FROM seats WHERE event_id = events.id) AS total_seats
				FROM events WHERE id = :id
				""").param("id", id).query(JdbcEvents::event).single();
	}

	/** The Event as persisted plus its generated General Admission zone; the version is its outbox row id. */
	private EventSnapshot snapshot(Event event) {
		long version = jdbc.sql("SELECT nextval(pg_get_serial_sequence('outbox', 'id'))").query(Long.class).single();
		List<EventSnapshot.Seat> seats = jdbc.sql("SELECT id, label FROM seats WHERE event_id = :event ORDER BY id")
			.param("event", event.id())
			.query((rs, row) -> new EventSnapshot.Seat(rs.getLong("id"), 1, Integer.parseInt(rs.getString("label"))))
			.list();
		return new EventSnapshot(event.id(), version, event.name(), event.description(), event.category(), event.venue(),
				event.city(), event.startsAt(), event.endsAt(), EventSnapshot.Status.valueOf(event.status().name()),
				event.seatCap(), event.holdMinutes(), event.totalSeats(), event.gated(),
				List.of(new EventSnapshot.Zone(event.id(), GENERAL_ADMISSION, 0.0, seats)));
	}

	/** Writes the snapshot to the outbox; its row id becomes the eventVersion. */
	private void publish(EventSnapshot snapshot) {
		String payload = EventSnapshot.toJson(snapshot);
		requireWithinLimit(payload);
		outbox.write(snapshot.eventVersion(), snapshot.eventId(), payload);
	}

	static void requireWithinLimit(String payload) {
		if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
			throw new IllegalArgumentException("event snapshot exceeds 12 MiB");
		}
	}

	private static Changed changed(ResultSet rs, int row) throws SQLException {
		return new Changed(event(rs, row), rs.getBoolean("changed"));
	}

	private static Event event(ResultSet rs, int row) throws SQLException {
		return new Event(rs.getLong("id"), rs.getString("name"), rs.getString("description"), rs.getString("category"),
				rs.getString("venue"), rs.getString("city"), EventStatus.valueOf(rs.getString("status")),
				instant(rs, "starts_at"), instant(rs, "ends_at"), rs.getInt("seat_cap"), rs.getInt("hold_minutes"),
				rs.getBoolean("gated"), rs.getInt("total_seats"));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

	private record Changed(Event event, boolean changed) {
	}
}
