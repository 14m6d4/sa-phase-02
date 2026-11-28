package com.example.ticket.web;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * PostgreSQL unreachable, hung, restarting or behind the open circuit breaker (#41): 503 with Retry-After, not 500, so
 * clients and the load harness wait and retry. Consulted after service-specific advice such as {@code WebErrors}; any
 * other database error keeps its usual handling.
 */
@AutoConfiguration
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class DatabaseUnavailable {

	@ExceptionHandler({ DataAccessException.class, TransactionException.class })
	ResponseEntity<ProblemDetail> unavailable(RuntimeException e) {
		if (matches(e)) {
			return answer();
		}
		throw e;
	}

	/**
	 * A failed or refused connection anywhere in the cause chain: SQLState class 08 (connection exception), 57P0x
	 * (server shutting down or crashed), 53300 (too many connections), or a connection exception type. When the
	 * rollback after such a failure fails too, the transaction reports the rollback ("Connection is closed", no
	 * SQLState) and keeps the original failure as its application exception, which is checked instead.
	 */
	static boolean matches(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof TransactionSystemException rollback && rollback.getApplicationException() != null
					&& matches(rollback.getApplicationException())) {
				return true;
			}
			if (t instanceof DataAccessResourceFailureException || t instanceof SQLTransientConnectionException
					|| t instanceof SQLNonTransientConnectionException) {
				return true;
			}
			if (t instanceof SQLException sql && sql.getSQLState() != null && (sql.getSQLState().startsWith("08")
					|| sql.getSQLState().startsWith("57P0") || sql.getSQLState().equals("53300"))) {
				return true;
			}
		}
		return false;
	}

	static ResponseEntity<ProblemDetail> answer() {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1")
			.body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "database unavailable, try again"));
	}
}
