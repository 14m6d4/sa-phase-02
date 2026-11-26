package com.example.ticket.identity.domain;

public class EmailTakenException extends RuntimeException {

	public EmailTakenException() {
		super("registration could not be completed");
	}
}
