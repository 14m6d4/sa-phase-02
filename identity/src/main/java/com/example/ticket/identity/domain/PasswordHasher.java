package com.example.ticket.identity.domain;

public interface PasswordHasher {

	String hash(String password);

	boolean matches(String password, String hash);
}
