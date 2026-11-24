package com.example.ticket.identity.domain;

public class LoginFailedException extends RuntimeException {

	public LoginFailedException() {
		super("wrong email or password");
	}
}
