package com.example.ticket.identity.domain;

public class InvalidRefreshTokenException extends RuntimeException {

	public InvalidRefreshTokenException() {
		super("refresh token is invalid, expired, or revoked");
	}
}
