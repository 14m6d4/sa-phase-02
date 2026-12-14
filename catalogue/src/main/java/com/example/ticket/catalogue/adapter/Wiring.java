package com.example.ticket.catalogue.adapter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.backoff.FixedBackOff;

import com.example.ticket.catalogue.adapter.messaging.CatalogueListener;
import com.example.ticket.events.SalesTopicProvisioner;
import com.example.ticket.catalogue.adapter.persistence.JdbcCatalogue;
import com.example.ticket.catalogue.adapter.persistence.JdbcOrderProjection;
import com.example.ticket.catalogue.domain.EventProjection;
import com.example.ticket.catalogue.domain.OrderProjection;

import tools.jackson.databind.json.JsonMapper;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	JdbcCatalogue jdbcCatalogue(JdbcClient jdbc, PlatformTransactionManager transactions,
			@Value("${catalogue.freshness.enabled:false}") boolean freshnessEnabled) {
		return new JdbcCatalogue(jdbc, transactions, freshnessEnabled);
	}

	@Bean
	OrderProjection orderProjection(JdbcClient jdbc, PlatformTransactionManager transactions,
			@Value("${catalogue.freshness.enabled:false}") boolean freshnessEnabled) {
		return new JdbcOrderProjection(jdbc, transactions, freshnessEnabled);
	}

	@Bean
	CatalogueListener catalogueListener(EventProjection events, OrderProjection orders, JsonMapper json) {
		return new CatalogueListener(events, orders, json);
	}

	@Bean
	SalesTopicProvisioner salesTopicProvisioner(KafkaAdmin kafkaAdmin,
			@Value("${catalogue.kafka.topic:ticket.sales.events.v1}") String topic,
			@Value("${catalogue.kafka.provision-topic:true}") boolean provisionTopic,
			@Value("${spring.kafka.listener.auto-startup:true}") boolean listenerAutoStartup,
			@Value("${catalogue.kafka.replication-factor:1}") short replicationFactor,
			@Value("${catalogue.kafka.min-insync-replicas:}") String minInsyncReplicas) {
		return new SalesTopicProvisioner(kafkaAdmin, topic, provisionTopic && listenerAutoStartup, replicationFactor,
				minInsyncReplicas);
	}

	/** Retries every second forever: unresolved input stalls its partition instead of being skipped. */
	@Bean
	DefaultErrorHandler kafkaErrorHandler() {
		return new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
	}

}
