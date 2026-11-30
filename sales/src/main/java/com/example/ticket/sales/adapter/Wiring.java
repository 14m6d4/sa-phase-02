package com.example.ticket.sales.adapter;

import java.net.http.HttpClient;
import java.time.Duration;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.jdbc.support.SQLErrorCodesFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestClient;

import com.example.ticket.sales.adapter.messaging.OutboxRelay;
import com.example.ticket.sales.adapter.payment.HttpPaymentProvider;
import com.example.ticket.sales.adapter.persistence.GuardedDataSource;
import com.example.ticket.sales.adapter.persistence.WriteTransactions;
import com.example.ticket.sales.domain.Admissions;
import com.example.ticket.sales.domain.Orders;
import com.example.ticket.sales.domain.PaymentProvider;
import com.example.ticket.sales.domain.Payments;
import com.example.ticket.sales.domain.PlaceOrder;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	PlaceOrder placeOrder(Orders orders, Admissions admissions) {
		return new PlaceOrder(orders, admissions);
	}

	@Bean
	Payments payments(Orders orders, PaymentProvider provider) {
		return new Payments(orders, provider);
	}

	/**
	 * Opens when half of the last 10 calls (at least 5) failed, timed out or took longer than {@code slowCall};
	 * probes again after 5 s.
	 */
	@Bean
	CircuitBreaker paymentBreaker(@Value("${sales.payment.slow-call}") Duration slowCall) {
		return CircuitBreaker.of("payment", CircuitBreakerConfig.custom()
			.slidingWindowSize(10)
			.minimumNumberOfCalls(5)
			.failureRateThreshold(50)
			.slowCallDurationThreshold(slowCall)
			.slowCallRateThreshold(50)
			.waitDurationInOpenState(Duration.ofSeconds(5))
			.build());
	}

	/**
	 * Wraps the pool in the database circuit breaker (#41): it opens when half of the last 10 connection acquisitions
	 * (at least 5) failed, refuses at once while open, and lets 3 probes through 2 s later; they close it as soon as
	 * PostgreSQL answers again.
	 */
	@Bean
	static BeanPostProcessor databaseBreaker() {
		CircuitBreaker breaker = CircuitBreaker.of("database", CircuitBreakerConfig.custom()
			.slidingWindowSize(10)
			.minimumNumberOfCalls(5)
			.failureRateThreshold(50)
			.waitDurationInOpenState(Duration.ofSeconds(2))
			.permittedNumberOfCallsInHalfOpenState(3)
			.build());
		return new BeanPostProcessor() {
			@Override
			public Object postProcessAfterInitialization(Object bean, String name) {
				return bean instanceof DataSource source && !(bean instanceof GuardedDataSource)
						? new GuardedDataSource(source, breaker) : bean;
			}
		};
	}

	/**
	 * Translates by spring-jdbc's PostgreSQL error-code table, so a lock held past lock_timeout is a
	 * CannotAcquireLockException (#83): Spring 7's default translator leaves it uncategorized. The table is named, not
	 * looked up through a connection, so translating during an outage costs no extra connection attempt. Applies to
	 * every JdbcTemplate: sales has one DataSource, PostgreSQL.
	 */
	@Bean
	static BeanPostProcessor postgresErrorCodes() {
		return new BeanPostProcessor() {
			@Override
			public Object postProcessAfterInitialization(Object bean, String name) {
				if (bean instanceof JdbcTemplate jdbc) {
					jdbc.setExceptionTranslator(new SQLErrorCodeSQLExceptionTranslator(
							SQLErrorCodesFactory.getInstance().getErrorCodes("PostgreSQL")));
				}
				return bean;
			}
		};
	}

	@Bean
	PaymentProvider paymentProvider(CircuitBreaker paymentBreaker, @Value("${sales.payment.url}") String url,
			@Value("${sales.payment.timeout}") Duration timeout) {
		var requests = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build());
		requests.setReadTimeout(timeout);
		return new HttpPaymentProvider(RestClient.builder().baseUrl(url).requestFactory(requests).build(), paymentBreaker);
	}

	@Bean
	@ConditionalOnProperty(name = "sales.outbox.enabled", havingValue = "true")
	OutboxRelay outboxRelay(JdbcClient jdbc, WriteTransactions transactions, KafkaTemplate<?, ?> kafka,
			@Value("${sales.outbox.topic:ticket.sales.events.v1}") String topic,
			@Value("${sales.outbox.poll-budget:3s}") Duration pollBudget, ObjectProvider<Tracer> tracer,
			ObjectProvider<Propagator> propagator) {
		return new OutboxRelay(jdbc, transactions, kafka, topic, pollBudget, tracer.getIfAvailable(),
				propagator.getIfAvailable());
	}

	/**
	 * Outbox rows not yet on Kafka (#39): relay lag in the hot-sale dashboard. Counted on the partial index of
	 * pending rows at each scrape; NaN while the database is unreachable.
	 */
	@Bean
	MeterBinder outboxBacklog(JdbcClient jdbc) {
		return registry -> Gauge.builder("sales.outbox.pending",
				() -> jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single())
			.description("outbox rows not yet published to Kafka")
			.register(registry);
	}

	/** Every instance sweeps every second; SKIP LOCKED keeps instances off each other's batches. */
	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	static class Sweeping {

		private final Orders orders;
		private final Payments payments;

		Sweeping(Orders orders, Payments payments) {
			this.orders = orders;
			this.payments = payments;
		}

		@Scheduled(fixedDelay = 1000)
		void sweep() {
			orders.sweep();
		}

		/**
		 * The orphan-charge voider, on every instance like the sweeper. A fixed rate gives each pass its own virtual
		 * thread: with virtual threads every fixed-delay task shares one scheduler thread, so a pass voiding many charges
		 * one provider call at a time held up the sweeper (#30, I9). Overlapping passes void different charges, each
		 * under its own lease.
		 */
		@Scheduled(fixedRate = 1000)
		void voidOrphanCharges() {
			payments.voidOrphanCharges();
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
