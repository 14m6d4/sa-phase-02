package com.example.ticket.sales.domain;

/** The Event is a Gated Event and the Customer brought no valid admission token for it. */
public class AdmissionRequiredException extends RuntimeException {

	public AdmissionRequiredException() {
		super("a Gated Event needs a valid admission token from its Waiting Room");
	}
}
