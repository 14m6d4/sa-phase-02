package com.example.ticket.sales.adapter.persistence;

import java.util.function.Consumer;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every write transaction of sales (#23): it gives up on a lock after 200 ms, which surfaces as
 * {@link org.springframework.dao.CannotAcquireLockException}. Retrying is the caller's choice.
 */
@Component
public class WriteTransactions {

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	WriteTransactions(JdbcClient jdbc, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
	}

	public <T> T execute(TransactionCallback<T> work) {
		return tx.execute(s -> {
			jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
			return work.doInTransaction(s);
		});
	}

	public void executeWithoutResult(Consumer<TransactionStatus> work) {
		execute(s -> {
			work.accept(s);
			return null;
		});
	}
}
