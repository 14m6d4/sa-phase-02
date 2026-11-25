package com.example.ticket.sales.adapter;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;

import com.example.ticket.sales.adapter.messaging.OutboxRelay;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PlaceOrder;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	PlaceOrder placeOrder(Orders orders) {
		return new PlaceOrder(orders);
	}

	@Bean
	@ConditionalOnProperty(name = "sales.outbox.enabled", havingValue = "true")
	OutboxRelay outboxRelay(JdbcClient jdbc, PlatformTransactionManager transactions, KafkaTemplate<?, ?> kafka,
			@Value("${sales.outbox.topic:ticket.sales.events.v1}") String topic,
			@Value("${sales.outbox.poll-budget:3s}") Duration pollBudget) {
		return new OutboxRelay(jdbc, transactions, kafka, topic, pollBudget);
	}

	/** Every instance sweeps every second; SKIP LOCKED keeps instances off each other's batches. */
	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	static class Sweeping {

		private final Orders orders;

		Sweeping(Orders orders) {
			this.orders = orders;
		}

		@Scheduled(fixedDelay = 1000)
		void sweep() {
			orders.sweep();
		}
	}

	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	@ConditionalOnProperty(name = "sales.outbox.enabled", havingValue = "true")
	@ConditionalOnProperty(name = "sales.outbox.scheduling", havingValue = "true", matchIfMissing = true)
	static class OutboxScheduling {

		private final OutboxRelay relay;

		OutboxScheduling(OutboxRelay relay) {
			this.relay = relay;
		}

		@Scheduled(fixedDelay = 50)
		void poll() {
			relay.poll();
		}
	}
}
