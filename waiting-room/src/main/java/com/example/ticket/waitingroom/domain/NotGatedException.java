package com.example.ticket.waitingroom.domain;

public class NotGatedException extends RuntimeException {

	public NotGatedException() {
		super("no such Gated Event");
	}

	public NotGatedException(Throwable cause) {
		super("no such Gated Event", cause);
	}
}
