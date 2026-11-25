package com.example.ticket.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

class PaymentStubTest {

	@Nested
	@SpringBootTest
	@AutoConfigureMockMvc
	class Healthy {

		@Autowired
		MockMvcTester mvc;

		@Test
		void chargingAKeyAgainChargesOnce() {
			assertThat(mvc.post().uri("/charges/1")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("CAPTURED");
			assertThat(mvc.post().uri("/charges/1")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("CAPTURED");
		}

		@Test
		void voidedChargeStaysVoided() {
			assertThat(mvc.post().uri("/charges/2")).hasStatus(200);
			assertThat(mvc.post().uri("/charges/2/void")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("VOIDED");
			assertThat(mvc.post().uri("/charges/2")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("VOIDED");
		}
	}

	@Nested
	@SpringBootTest(properties = { "stub.latency=300ms", "stub.failure-rate=1" })
	@AutoConfigureMockMvc
	class Failing {

		@Autowired
		MockMvcTester mvc;

		@Autowired
		PaymentStubApplication stub;

		@Test
		void answersAfterTheLatencyAndFailsAtTheFailureRate() {
			long start = System.nanoTime();
			assertThat(mvc.post().uri("/charges/1")).hasStatus(503);
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
			assertThat(stub.charges).isEmpty();
		}

		@Test
		void healthAnswersImmediatelyWithoutFailureInjection() {
			long start = System.nanoTime();
			assertThat(mvc.get().uri("/health")).hasStatus(200).bodyJson().extractingPath("$.status").isEqualTo("UP");
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(300));
		}
	}
}
