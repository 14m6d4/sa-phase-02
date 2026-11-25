package com.example.ticket.catalogue.domain;

public interface EventProjection {

	void apply(EventDefinition definition);

}
