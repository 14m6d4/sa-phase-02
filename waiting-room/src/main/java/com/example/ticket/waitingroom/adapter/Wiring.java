package com.example.ticket.waitingroom.adapter;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import com.example.ticket.waitingroom.adapter.messaging.KafkaGatedEvents;
import com.example.ticket.events.SalesTopicProvisioner;
import com.example.ticket.waitingroom.adapter.token.RsaAdmissionTokens;
import com.example.ticket.waitingroom.domain.AdmissionTokens;
import com.example.ticket.waitingroom.domain.GatedEvents;
import com.example.ticket.waitingroom.domain.Line;
import com.example.ticket.waitingroom.domain.WaitingRoom;

import com.nimbusds.jose.jwk.RSAKey;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/** Builds the framework-free domain use case from its adapters. */
@Configuration
class Wiring {

	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	@Bean
	KafkaGatedEvents gatedEvents(Clock clock) {
		return new KafkaGatedEvents(clock);
	}

	@Bean
	SalesTopicProvisioner salesTopicProvisioner(KafkaAdmin kafkaAdmin,
			@Value("${waiting-room.kafka.topic:ticket.sales.events.v1}") String topic,
			@Value("${waiting-room.kafka.provision-topic:true}") boolean provisionTopic,
			@Value("${spring.kafka.listener.auto-startup:true}") boolean listenerAutoStartup,
			@Value("${waiting-room.kafka.replication-factor:1}") short replicationFactor,
			@Value("${waiting-room.kafka.min-insync-replicas:}") String minInsyncReplicas) {
		return new SalesTopicProvisioner(kafkaAdmin, topic, provisionTopic && listenerAutoStartup, replicationFactor,
				minInsyncReplicas);
	}

	/** The Admission tokens' signing key; its public half is this service's JWKS. */
	@Bean
	RSAKey admissionKey(@Value("${waiting-room.signing.key-file:}") String keyFile) {
		return RsaAdmissionTokens.signingKey(keyFile);
	}

	@Bean
	AdmissionTokens admissionTokens(RSAKey admissionKey, @Value("${waiting-room.issuer}") String issuer, Clock clock) {
		return new RsaAdmissionTokens(admissionKey, issuer, clock);
	}

	@Bean
	WaitingRoom waitingRoom(GatedEvents events, Line line, AdmissionTokens tokens,
			@Value("${waiting-room.admissions-per-second}") double admissionsPerSecond) {
		return new WaitingRoom(events, line, tokens, admissionsPerSecond);
	}

	/** sales fetches the admission tokens' public key without a Customer token; everything else needs one. */
	@Bean
	@Order(0)
	SecurityFilterChain publicKeys(HttpSecurity http) {
		return http.securityMatcher("/.well-known/jwks.json")
			.authorizeHttpRequests(r -> r.anyRequest().permitAll())
			.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(c -> c.disable())
			.build();
	}

	/**
	 * Every instance runs an Admission round every 100 ms; the line's token bucket keeps the overall pace. The
	 * counter {@code waiting_room_admissions_total}, summed over instances, is the Admission rate of the hot-sale
	 * dashboard (#39).
	 */
	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	static class Admitting {

		private final WaitingRoom waitingRoom;
		private final Counter admissions;

		Admitting(WaitingRoom waitingRoom, MeterRegistry meters) {
			this.waitingRoom = waitingRoom;
			this.admissions = Counter.builder("waiting_room.admissions")
				.description("Customers admitted from a Waiting Room")
				.register(meters);
		}

		@Scheduled(fixedDelay = 100)
		void admit() {
			admissions.increment(waitingRoom.admitDue());
		}
	}
}
