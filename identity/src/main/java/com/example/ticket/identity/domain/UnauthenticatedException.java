package com.example.ticket.identity.domain;

public class UnauthenticatedException extends RuntimeException {

	public UnauthenticatedException() {
		super("authentication required");
	}
}
