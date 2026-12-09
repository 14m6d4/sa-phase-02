package com.example.ticket.waitingroom.domain;

/** The client address has used up its places in this Event's Waiting Room; joining again never helps. */
public class AddressFullException extends RuntimeException {

	public AddressFullException() {
		super("this address already holds its places in this Waiting Room");
	}
}
