package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Integration tests for Redis failed-login rate limiting (> 10 failed logins/min per account or IP -> 429, #32). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LoginRateLimitTest {

	@Autowired
	MockMvcTester mvc;

	private AuthTestClient client;

	@BeforeEach
	void setUp() {
		client = new AuthTestClient(mvc);
	}

	@Test
	void eleventhFailedLoginForOneAccountReturns429WithRetryAfterEvenAcrossDifferentIps() {
		String email = AuthTestClient.uniqueEmail("rl");
		assertThat(client.register(email, "secret-pass-1")).hasStatus(201);

		for (int i = 1; i <= 10; i++) {
			String variant = (i % 2 == 0) ? email.toUpperCase() : " " + email + " ";
			assertThat(client.login(variant, "wrong-password", "203.0.113." + i)).hasStatus(401);
		}

		MvcTestResult eleventh = client.login(email, "wrong-password", "203.0.113.99");
		assertThat(eleventh).hasStatus(429);
		assertThat(Long.parseLong(eleventh.getResponse().getHeader(HttpHeaders.RETRY_AFTER))).isGreaterThanOrEqualTo(1L);
	}

	@Test
	void eleventhFailedLoginFromOneIpReturns429EvenAcrossDifferentAccounts() {
		String attackerIp = "198.51.100.77";

		for (int i = 1; i <= 10; i++) {
			assertThat(client.login("spray-" + i + "-" + UUID.randomUUID() + "@example.com", "wrong", attackerIp))
				.hasStatus(401);
		}

		MvcTestResult eleventh = client.login("spray-11-" + UUID.randomUUID() + "@example.com", "wrong", attackerIp);
		assertThat(eleventh).hasStatus(429);
		assertThat(eleventh.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
	}

	@Test
	void concurrentBurstChargesBothAccountAndIpCountersAndBlocksAllAboveTen() throws Exception {
		String email = AuthTestClient.uniqueEmail("rl");
		assertThat(client.register(email, "secret-pass-1")).hasStatus(201);
		String ip = "198.51.100.88";
		int total = 25;

		// Pre-charge the account with 8 failures from other IPs so a concurrent burst from `ip` saturates
		// `account` while `ip` is still below 10; losing racers must still charge `ip` up to 10.
		for (int i = 0; i < 8; i++) {
			assertThat(client.login(email, "wrong", "203.0.113." + (120 + i))).hasStatus(401);
		}

		CountDownLatch ready = new CountDownLatch(total);
		CountDownLatch go = new CountDownLatch(1);
		List<Integer> statuses = new ArrayList<>(total);
		try (var pool = Executors.newFixedThreadPool(total)) {
			List<Future<Integer>> futures = new ArrayList<>(total);
			for (int i = 0; i < total; i++) {
				Callable<Integer> attempt = () -> {
					ready.countDown();
					go.await();
					return client.login(email, "wrong", ip).getResponse().getStatus();
				};
				futures.add(pool.submit(attempt));
			}
			ready.await();
			go.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get());
			}
		}

		assertThat(statuses.stream().filter(s -> s == 401).count()).isEqualTo(2);
		assertThat(statuses.stream().filter(s -> s == 429).count()).isEqualTo(total - 2);
		// Cross-key check: `ip` was charged to 10 by the burst, so pivoting to another account is blocked immediately
		assertThat(client.login(AuthTestClient.uniqueEmail("pivot"), "wrong", ip)).hasStatus(429);
	}

	@Test
	void blocksAtLeast99PercentOfOneThousandFailedLogins() {
		String email = AuthTestClient.uniqueEmail("s3");
		assertThat(client.register(email, "secret-pass-1")).hasStatus(201);
		String ip = "198.51.100.150";
		int blocked = 0;
		int unauthorized = 0;

		for (int i = 0; i < 1000; i++) {
			int status = client.login(email, "wrong-" + i, ip).getResponse().getStatus();
			if (status == 429) {
				blocked++;
			}
			else if (status == 401) {
				unauthorized++;
			}
		}

		assertThat(unauthorized).isEqualTo(10);
		assertThat(blocked).isEqualTo(990);
	}

	@Test
	void successfulLoginsDoNotTriggerFailedLoginRateLimit() {
		String email = AuthTestClient.uniqueEmail("rl");
		assertThat(client.register(email, "secret-pass-1")).hasStatus(201);
		String ip = "198.51.100.99";

		for (int i = 0; i < 15; i++) {
			assertThat(client.login(email, "secret-pass-1", ip)).hasStatus(200);
		}
	}
}
