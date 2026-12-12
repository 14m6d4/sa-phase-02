package com.example.ticket.sales.adapter.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.example.ticket.sales.domain.Order;
import com.example.ticket.sales.domain.Page;
import com.example.ticket.sales.domain.PageRequest;
import com.example.ticket.sales.domain.Ticket;
import com.example.ticket.sales.domain.TicketStatus;
import com.example.ticket.sales.domain.Tickets;

@Repository
class JdbcTickets implements Tickets {

	private static final String FROM = """
			FROM tickets t JOIN orders o ON o.id = t.order_id JOIN events e ON e.id = o.event_id
			JOIN seats s ON s.id = t.seat_id
			WHERE o.customer_id = :customer""";

	private static final String COLUMNS = """
			SELECT t.id, t.order_id, o.created_at AS order_created_at, o.event_id, e.name, e.venue, e.city,
			       e.starts_at, s.id AS seat_id, s.label, t.status, t.created_at
			""";

	private final JdbcClient jdbc;

	JdbcTickets(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Two statements: the count, then the page. */
	@Override
	public Page<Ticket> mine(long customerId, Long eventId, TicketStatus status, PageRequest page) {
		String where = FROM + "\n" + """
				 AND (CAST(:event AS bigint) IS NULL OR o.event_id = :event)
				 AND (CAST(:status AS text) IS NULL OR t.status = :status)""";
		String statusName = status == null ? null : status.name();
		long total = jdbc.sql("SELECT count(*) " + where)
			.param("customer", customerId)
			.param("event", eventId)
			.param("status", statusName)
			.query(Long.class)
			.single();
		List<Ticket> content = jdbc.sql(COLUMNS + where + " ORDER BY t.created_at DESC, t.id DESC LIMIT :limit OFFSET :offset")
			.param("customer", customerId)
			.param("event", eventId)
			.param("status", statusName)
			.param("limit", page.size())
			.param("offset", page.offset())
			.query((rs, n) -> ticket(rs))
			.list();
		return new Page<>(content, total, page);
	}

	@Override
	public Optional<Ticket> find(long customerId, long ticketId) {
		return jdbc.sql(COLUMNS + FROM + " AND t.id = :ticket")
			.param("customer", customerId)
			.param("ticket", ticketId)
			.query((rs, n) -> ticket(rs))
			.optional();
	}

	private static Ticket ticket(ResultSet rs) throws SQLException {
		return new Ticket(rs.getLong("id"), rs.getLong("order_id"), instant(rs, "order_created_at"),
				rs.getLong("event_id"), rs.getString("name"), rs.getString("venue"), rs.getString("city"),
				instant(rs, "starts_at"), Order.Item.fromSeat(rs.getLong("seat_id"), rs.getString("label")),
				TicketStatus.valueOf(rs.getString("status")), instant(rs, "created_at"));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		return rs.getObject(column, OffsetDateTime.class).toInstant();
	}
}
