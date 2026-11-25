package com.example.ticket.identity.adapter.persistence;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.Customers;
import com.example.ticket.identity.domain.EmailTakenException;

@Repository
class JdbcCustomers implements Customers {

	private final JdbcClient jdbc;

	JdbcCustomers(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Customer add(String email, String passwordHash, String fullName) {
		return jdbc.sql("""
				INSERT INTO customers (email, password_hash, full_name) VALUES (:email, :hash, :name)
				ON CONFLICT (email) DO NOTHING
				RETURNING id, email, password_hash, full_name, role""")
			.param("email", email).param("hash", passwordHash).param("name", fullName)
			.query(Customer.class).optional().orElseThrow(EmailTakenException::new);
	}

	@Override
	public Optional<Customer> byEmail(String email) {
		return jdbc.sql("SELECT id, email, password_hash, full_name, role FROM customers WHERE email = :email")
			.param("email", email).query(Customer.class).optional();
	}

	@Override
	public Optional<Customer> byActiveSession(long customerId, UUID familyId) {
		return jdbc.sql("""
				SELECT c.id, c.email, c.password_hash, c.full_name, c.role
				FROM refresh_families f
				JOIN customers c ON c.id = f.customer_id
				WHERE f.id = :familyId AND c.id = :customerId AND f.revoked_at IS NULL""")
			.param("familyId", familyId).param("customerId", customerId)
			.query(Customer.class).optional();
	}
}
