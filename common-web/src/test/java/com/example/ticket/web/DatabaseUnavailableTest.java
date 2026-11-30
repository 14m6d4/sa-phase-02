package com.example.ticket.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/** #41: an unreachable database is 503 with Retry-After; any other database error keeps its handling. */
class DatabaseUnavailableTest {

	private final DatabaseUnavailable advice = new DatabaseUnavailable();

	@Test
	void unreachableDatabaseIs503() {
		for (RuntimeException e : new RuntimeException[] {
				new CannotGetJdbcConnectionException("pool timed out", new SQLTransientConnectionException("timeout")),
				new CannotCreateTransactionException("no connection", new SQLTransientConnectionException("open")),
				new UncategorizedSQLException("query", "SELECT 1", new SQLException("closed", "08003")),
				new UncategorizedSQLException("query", "SELECT 1", new SQLException("terminating", "57P01")),
				new UncategorizedSQLException("query", "SELECT 1", new SQLException("too many", "53300")) }) {
			var answer = advice.unavailable(e);
			assertThat(answer.getStatusCode().value()).isEqualTo(503);
			assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("1");
		}
	}

	@Test
	void aFailedRollbackAfterALostConnectionIs503() {
		var rollback = new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed"));
		rollback.initApplicationException(new DataAccessResourceFailureException("I/O error",
				new SQLException("An I/O error occurred while sending to the backend.", "08006")));
		assertThat(advice.unavailable(rollback).getStatusCode().value()).isEqualTo(503);

		var unrelated = new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed"));
		unrelated.initApplicationException(new IllegalStateException("a bug"));
		assertThatThrownBy(() -> advice.unavailable(unrelated)).isSameAs(unrelated);
	}

	@Test
	void otherDatabaseErrorsAreLeftAlone() {
		var constraint = new DataIntegrityViolationException("dup", new SQLException("dup", "23505"));
		assertThatThrownBy(() -> advice.unavailable(constraint)).isSameAs(constraint);
	}
}
