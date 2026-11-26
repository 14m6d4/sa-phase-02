package com.example.ticket.waitingroom.domain;

import java.time.Instant;

/** A Customer's place in the Waiting Room of one Gated Event. */
public sealed interface Place {

	/** Still in line; {@code ahead} Customers are before this one. */
	record Waiting(long ahead) implements Place {
	}

	/** Admitted: may place an Order for the Event until {@code until}. */
	record Admitted(Instant until) implements Place {
	}
}
