package com.example.ticket.catalogue.adapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import com.example.ticket.catalogue.adapter.persistence.JdbcCatalogue;
import com.example.ticket.catalogue.adapter.persistence.JdbcOrderProjection;
import com.example.ticket.catalogue.domain.OrderProjection;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	JdbcCatalogue jdbcCatalogue(JdbcClient jdbc, PlatformTransactionManager transactions) {
		return new JdbcCatalogue(jdbc, transactions);
	}

	@Bean
	OrderProjection orderProjection(JdbcClient jdbc, PlatformTransactionManager transactions) {
		return new JdbcOrderProjection(jdbc, transactions);
	}

}
