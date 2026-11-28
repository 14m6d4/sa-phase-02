package com.example.ticket.sales.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.Connection;
import java.time.Duration;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.example.ticket.sales.TestcontainersConfiguration;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WriteTransactionsTest {

	@Autowired
	WriteTransactions transactions;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	DataSource dataSource;

	@BeforeEach
	void probeRow() {
		jdbc.sql("CREATE TABLE IF NOT EXISTS lock_probe (id int PRIMARY KEY, n int NOT NULL)").update();
		jdbc.sql("INSERT INTO lock_probe VALUES (1, 0) ON CONFLICT DO NOTHING").update();
	}

	/** #23: every write transaction gives up on a lock after 200 ms instead of waiting on it. */
	@Test
	void aWriteGivesUpOnAHeldLockAsCannotAcquireLock() throws Exception {
		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			holder.createStatement().execute("SELECT * FROM lock_probe WHERE id = 1 FOR UPDATE");

			assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertThatThrownBy(() -> transactions
				.execute(s -> jdbc.sql("UPDATE lock_probe SET n = n + 1 WHERE id = 1").update()))
				.isInstanceOf(CannotAcquireLockException.class));

			holder.rollback();
		}
	}
}
