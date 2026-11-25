package com.example.ticket.identity.domain;

import java.util.function.Supplier;

/** Runs a multi-step domain write atomically in a single database transaction. */
public interface Transactions {

	<T> T execute(Supplier<T> work);
}
