package com.example.ticket.waitingroom.domain;

public class WaitingRoomUnavailableException extends RuntimeException {

	public WaitingRoomUnavailableException() {
		super("Waiting Room unavailable, try again");
	}

	public WaitingRoomUnavailableException(Throwable cause) {
		super("Waiting Room unavailable, try again", cause);
	}
}
