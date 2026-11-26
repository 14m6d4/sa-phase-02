package com.example.ticket.waitingroom.domain;

import java.util.Collection;
import java.util.Optional;

/** Port to what sales published about its Events. */
public interface GatedEvents {

	/** Empty when the Event is unknown, not gated, or past its sale (cancelled or started). */
	Optional<SaleStage> stage(long eventId);

	/** The Gated Events whose sale is open now, so Admission runs for them. */
	Collection<Long> onSale();
}
