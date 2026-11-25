package com.example.ticket.catalogue.adapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.backoff.FixedBackOff;

import com.example.ticket.catalogue.adapter.messaging.CatalogueListener;
import com.example.ticket.catalogue.adapter.persistence.JdbcCatalogue;
import com.example.ticket.catalogue.adapter.persistence.JdbcOrderProjection;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.OrderProjection;

import tools.jackson.databind.json.JsonMapper;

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

	@Bean
	CatalogueListener catalogueListener(EventProjection events, OrderProjection orders, JsonMapper json) {
		return new CatalogueListener(events, orders, json);
	}

	/** Retries every second forever: unresolved input stalls its partition instead of being skipped. */
	@Bean
	DefaultErrorHandler kafkaErrorHandler() {
		return new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
	}

}
