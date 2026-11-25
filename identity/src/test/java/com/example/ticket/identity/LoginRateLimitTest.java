package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Integration tests for Redis failed-login rate limiting (> 10 failed logins/min per account or IP -> 429, #32). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LoginRateLimitTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void eleventhFailedLoginForOneAccountReturns429WithRetryAfterEvenAcrossDifferentIps() {
		String email = uniqueEmail();
		register(email);

		for (int i = 1; i <= 10; i++) {
			String variant = (i % 2 == 0) ? email.toUpperCase() : " " + email + " ";
			assertThat(login(variant, "wrong-password", "203.0.113." + i)).hasStatus(401);
		}

		MvcTestResult eleventh = login(email, "wrong-password", "203.0.113.99");
		assertThat(eleventh).hasStatus(429);
		assertThat(Long.parseLong(eleventh.getResponse().getHeader(HttpHeaders.RETRY_AFTER))).isGreaterThanOrEqualTo(1L);
	}

	@Test
	void eleventhFailedLoginFromOneIpReturns429EvenAcrossDifferentAccounts() {
		String attackerIp = "198.51.100.77";

		for (int i = 1; i <= 10; i++) {
			assertThat(login("spray-" + i + "-" + UUID.randomUUID() + "@example.com", "wrong", attackerIp))
				.hasStatus(401);
		}

		MvcTestResult eleventh = login("spray-11-" + UUID.randomUUID() + "@example.com", "wrong", attackerIp);
		assertThat(eleventh).hasStatus(429);
		assertThat(eleventh.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
	}

	@Test
	void concurrentBurstOfFailedLoginsAllowsExactlyTen401sAndBlocksTheRestWith429() throws Exception {
		String email = uniqueEmail();
		register(email);
		String ip = "198.51.100.88";
		int total = 25;

		CountDownLatch ready = new CountDownLatch(total);
		CountDownLatch go = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>(total);
		try (var pool = Executors.newFixedThreadPool(total)) {
			List<Future<Integer>> futures = new ArrayList<>(total);
			for (int i = 0; i < total; i++) {
				Callable<Integer> attempt = () -> {
					ready.countDown();
					go.await();
					return login(email, "wrong", ip).getResponse().getStatus();
				};
				futures.add(pool.submit(attempt));
			}
			ready.await();
			go.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get());
			}
		}

		assertThat(statuses.stream().filter(s -> s == 401).count()).isEqualTo(10);
		assertThat(statuses.stream().filter(s -> s == 429).count()).isEqualTo(total - 10);
	}

	@Test
	void successfulLoginsDoNotTriggerFailedLoginRateLimit() {
		String email = uniqueEmail();
		register(email);
		String ip = "198.51.100.99";

		for (int i = 0; i < 15; i++) {
			assertThat(login(email, "secret1", ip)).hasStatus(200);
		}
	}

	private void register(String email) {
		assertThat(mvc.post().uri("/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"secret1\",\"fullName\":\"Rate Tester\"}".formatted(email))
			.exchange()).hasStatus(201);
	}

	private MvcTestResult login(String email, String password, String ip) {
		return mvc.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password))
			.with(req -> {
				req.setRemoteAddr(ip);
				return req;
			})
			.exchange();
	}

	private static String uniqueEmail() {
		return "rl-" + UUID.randomUUID() + "@example.com";
	}
}
