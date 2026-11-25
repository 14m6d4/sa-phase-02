package com.example.ticket.sales.adapter.payment;

import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.example.ticket.sales.domain.PaymentProvider;
import com.example.ticket.sales.domain.PaymentUnavailableException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/** payment-stub over HTTP: every call bounded by the client's timeout and guarded by the circuit breaker. */
public class HttpPaymentProvider implements PaymentProvider {

	private final RestClient http;
	private final CircuitBreaker breaker;

	public HttpPaymentProvider(RestClient http, CircuitBreaker breaker) {
		this.http = http;
		this.breaker = breaker;
	}

	@Override
	public void charge(long orderId) {
		post("/charges/{key}", orderId);
	}

	@Override
	public void voidCharge(long orderId) {
		post("/charges/{key}/void", orderId);
	}

	private void post(String path, long key) {
		try {
			breaker.executeRunnable(() -> http.post().uri(path, key).retrieve().toBodilessEntity());
		}
		catch (CallNotPermittedException | RestClientException e) {
			throw new PaymentUnavailableException(e);
		}
	}
}
