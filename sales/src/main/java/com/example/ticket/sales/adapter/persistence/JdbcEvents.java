package com.example.ticket.sales.adapter.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.sales.domain.Event;
import com.example.ticket.sales.domain.EventStatus;
import com.example.ticket.sales.domain.Events;
import com.example.ticket.sales.domain.NotFoundException;

@Repository
class JdbcEvents implements Events {

	private final JdbcClient jdbc;
	private final TransactionTemplate tx;

	JdbcEvents(JdbcClient jdbc, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
	}

	@Override
	public Event create(String name, Instant startsAt, int seatCap, int holdMinutes, boolean gated, int totalSeats) {
		return tx.execute(s -> {
			long id = jdbc.sql("""
					INSERT INTO events (name, status, starts_at, seat_cap, hold_minutes, gated)
					VALUES (:name, 'UPCOMING', :startsAt, :cap, :hold, :gated) RETURNING id""")
				.param("name", name)
				.param("startsAt", startsAt.atOffset(ZoneOffset.UTC))
				.param("cap", seatCap)
				.param("hold", holdMinutes)
				.param("gated", gated)
				.query(Long.class)
				.single();
			jdbc.sql("INSERT INTO seats (event_id, label) SELECT :id, n::text FROM generate_series(1, :total) n")
				.param("id", id)
				.param("total", totalSeats)
				.update();
			return new Event(id, name, EventStatus.UPCOMING, startsAt, seatCap, holdMinutes, gated, totalSeats);
		});
	}

	@Override
	public Event changeStatus(long id, EventStatus to) {
		return tx.execute(s -> {
			jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
			return jdbc.sql("""
					UPDATE events SET status = :to WHERE id = :id AND status = ANY(:from)
					RETURNING id, name, status, starts_at, seat_cap, hold_minutes, gated,
					          (SELECT count(*) FROM seats WHERE event_id = events.id) AS total_seats""")
				.param("to", to.name())
				.param("id", id)
				.param("from", to.reachableFrom().stream().map(Enum::name).toArray(String[]::new))
				.query(JdbcEvents::event)
				.optional()
				.orElseThrow(() -> rejectChange(id, to));
		});
	}

	/** Nothing updated: no such Event (404), or its status cannot change to {@code to}. Failure path only. */
	private RuntimeException rejectChange(long id, EventStatus to) {
		return jdbc.sql("SELECT status FROM events WHERE id = :id").param("id", id).query(String.class).optional()
			.<RuntimeException>map(from -> new IllegalArgumentException("cannot change an event from %s to %s".formatted(from, to)))
			.orElseGet(() -> new NotFoundException("no such event"));
	}

	private static Event event(ResultSet rs, int row) throws SQLException {
		return new Event(rs.getLong("id"), rs.getString("name"), EventStatus.valueOf(rs.getString("status")),
				rs.getObject("starts_at", OffsetDateTime.class).toInstant(), rs.getInt("seat_cap"), rs.getInt("hold_minutes"),
				rs.getBoolean("gated"), rs.getInt("total_seats"));
	}
}
