package com.example.ticket.sales.adapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PlaceOrder;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	PlaceOrder placeOrder(Orders orders) {
		return new PlaceOrder(orders);
	}
}
