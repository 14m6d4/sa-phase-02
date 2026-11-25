package com.example.ticket.payment;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stands in for a payment provider (#18). The key of a charge is the caller's Order id: charging a key again
 * charges nothing more, voiding a key nobody charged records it voided so a late charge cannot capture it.
 * Every call waits {@code stub.latency}, then fails with 503 at {@code stub.failure-rate} (0 to 1) before it
 * touches any charge. Charges live in memory: a restart forgets them.
 */
@SpringBootApplication
@RestController
public class PaymentStubApplication {

	private final Map<Long, String> charges = new ConcurrentHashMap<>();
	private final Duration latency;
	private final double failureRate;

	PaymentStubApplication(@Value("${stub.latency:100ms}") Duration latency, @Value("${stub.failure-rate:0}") double failureRate) {
		this.latency = latency;
		this.failureRate = failureRate;
	}

	public static void main(String[] args) {
		SpringApplication.run(PaymentStubApplication.class, args);
	}

	@PostMapping("/charges/{key}")
	ResponseEntity<Charge> charge(@PathVariable long key) throws InterruptedException {
		return answer(() -> new Charge(key, charges.computeIfAbsent(key, k -> "CAPTURED")));
	}

	@PostMapping("/charges/{key}/void")
	ResponseEntity<Charge> voidCharge(@PathVariable long key) throws InterruptedException {
		return answer(() -> {
			charges.put(key, "VOIDED");
			return new Charge(key, "VOIDED");
		});
	}

	@GetMapping("/charges/{key}")
	ResponseEntity<Charge> read(@PathVariable long key) {
		return ResponseEntity.ofNullable(charges.containsKey(key) ? new Charge(key, charges.get(key)) : null);
	}

	private ResponseEntity<Charge> answer(java.util.function.Supplier<Charge> work) throws InterruptedException {
		Thread.sleep(latency);
		if (ThreadLocalRandom.current().nextDouble() < failureRate) {
			return ResponseEntity.status(503).build();
		}
		return ResponseEntity.ok(work.get());
	}

	record Charge(long key, String status) {
	}
}
