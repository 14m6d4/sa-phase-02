package com.example.ticket.catalogue.domain;

public interface OrderProjection {

	void apply(OrderChange change);

}
