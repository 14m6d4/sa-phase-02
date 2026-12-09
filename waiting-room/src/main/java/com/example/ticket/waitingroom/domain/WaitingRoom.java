package com.example.ticket.waitingroom.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Joining the Waiting Room of a Gated Event, asking for one's place, and handing out Admission at a fixed pace. */
public class WaitingRoom {

	/** Polls never wait longer than this, so an Admission is noticed well within its lifetime. */
	private static final long MAX_RETRY_AFTER_SECONDS = 5;

	private final GatedEvents events;
	private final Line line;
	private final AdmissionTokens tokens;
	private final double admissionsPerSecond;

	public WaitingRoom(GatedEvents events, Line line, AdmissionTokens tokens, double admissionsPerSecond) {
		if (!(admissionsPerSecond > 0)) {
			throw new IllegalArgumentException("admissionsPerSecond must be positive");
		}
		this.events = events;
		this.line = line;
		this.tokens = tokens;
		this.admissionsPerSecond = admissionsPerSecond;
	}

	/**
	 * @param address the client's network address, as the gateway saw it
	 * @throws NotGatedException when the Event is not a Gated Event whose sale is upcoming or open
	 * @throws AddressFullException when the address has no place left in this Waiting Room
	 */
	public Standing join(long customerId, long eventId, String address) {
		SaleStage stage = events.stage(eventId).orElseThrow(NotGatedException::new);
		return standing(customerId, eventId, line.join(eventId, customerId, stage == SaleStage.BEFORE_SALE, address));
	}

	/**
	 * @throws NotInWaitingRoomException when the Customer has no place, or its Admission lapsed
	 */
	public Standing standing(long customerId, long eventId) {
		return line.find(eventId, customerId).map(place -> standing(customerId, eventId, place))
			.orElseThrow(NotInWaitingRoomException::new);
	}

	/**
	 * One Admission round for every open Gated Event; every instance runs it, the line keeps the pace.
	 *
	 * @return how many Customers this round admitted
	 */
	public int admitDue() {
		int admitted = 0;
		for (long eventId : events.onSale()) {
			try {
				admitted += line.admit(eventId);
			}
			catch (WaitingRoomUnavailableException e) {
				break; // the store is down for every Event alike; the next round tries again
			}
		}
		return admitted;
	}

	private Standing standing(long customerId, long eventId, Place place) {
		return switch (place) {
			case Place.Admitted admitted -> {
				// a token's expiry has whole seconds; report the one it carries
				Instant until = admitted.until().truncatedTo(ChronoUnit.SECONDS);
				yield Standing.admitted(tokens.sign(customerId, eventId, until), until);
			}
			case Place.Waiting waiting -> Standing.waiting(waiting.ahead(), retryAfter(waiting.ahead()));
		};
	}

	/** About when this Customer's turn comes at the Admission rate, between 1 s and the cap. */
	private long retryAfter(long ahead) {
		long seconds = (long) Math.ceil((ahead + 1) / admissionsPerSecond);
		return Math.clamp(seconds, 1, MAX_RETRY_AFTER_SECONDS);
	}
}
