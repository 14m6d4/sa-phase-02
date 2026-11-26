package com.example.ticket.waitingroom.domain;

/** Where a Gated Event's sale stands, as far as its Waiting Room cares. */
public enum SaleStage {
	/** Upcoming: those who join now get a random place ahead of every later arrival. */
	BEFORE_SALE,
	/** On Sale and not started: later arrivals line up in order of arrival, and Admission runs. */
	ON_SALE
}
