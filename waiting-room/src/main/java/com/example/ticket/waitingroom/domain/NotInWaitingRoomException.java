package com.example.ticket.waitingroom.domain;

public class NotInWaitingRoomException extends RuntimeException {

	public NotInWaitingRoomException() {
		super("not in the Waiting Room of this Event");
	}

	public NotInWaitingRoomException(Throwable cause) {
		super("not in the Waiting Room of this Event", cause);
	}
}
