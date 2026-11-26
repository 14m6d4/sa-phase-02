package com.example.ticket.sales.adapter.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DelegatingDataSource;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/**
 * The circuit breaker around the database (#18, #41): every connection sales takes, for a request, the sweeper, the
 * voider or the relay, asks the breaker first. Failed acquisitions (Hikari gives up after its connectionTimeout) count
 * against it; once it opens, a request is refused at once instead of each one waiting the timeout, so threads do not
 * pile up while PostgreSQL is away. Refusals surface as a connection failure, which the web layer answers with 503.
 */
public class GuardedDataSource extends DelegatingDataSource {

	private final CircuitBreaker breaker;

	public GuardedDataSource(DataSource target, CircuitBreaker breaker) {
		super(target);
		this.breaker = breaker;
	}

	@Override
	public Connection getConnection() throws SQLException {
		return guarded(() -> super.getConnection());
	}

	@Override
	public Connection getConnection(String username, String password) throws SQLException {
		return guarded(() -> super.getConnection(username, password));
	}

	private Connection guarded(Acquisition acquisition) throws SQLException {
		if (!breaker.tryAcquirePermission()) {
			throw new SQLTransientConnectionException("database circuit breaker is open");
		}
		long started = System.nanoTime();
		try {
			Connection connection = acquisition.get();
			breaker.onSuccess(System.nanoTime() - started, TimeUnit.NANOSECONDS);
			return connection;
		}
		catch (SQLException | RuntimeException e) {
			breaker.onError(System.nanoTime() - started, TimeUnit.NANOSECONDS, e);
			throw e;
		}
	}

	@FunctionalInterface
	private interface Acquisition {
		Connection get() throws SQLException;
	}
}
