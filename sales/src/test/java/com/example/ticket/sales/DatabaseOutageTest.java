package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * #41: with PostgreSQL hung (paused), sales answers 503 within 1 s, the circuit breaker then refuses at once, readiness
 * fails while liveness holds, and Orders are placed again within 10 s of PostgreSQL coming back. Its own container, so
 * pausing it touches no other test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class DatabaseOutageTest {

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18"));

	static {
		POSTGRES.start();
	}

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> TestTokens.accessJwksUri);
		registry.add("sales.admission.jwk-set-uri", () -> TestTokens.admissionJwksUri);
		registry.add("sales.payment.url", () -> FakeProvider.url);
	}

	@LocalServerPort
	int apiPort;

	@LocalManagementPort
	int managementPort;

	@Autowired
	JdbcClient jdbc;

	private final RestClient http = RestClient.builder()
		.defaultStatusHandler(HttpStatusCode::isError, (request, response) -> { })
		.build();

	@AfterEach
	void resume() {
		if (paused()) {
			DockerClientFactory.instance().client().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
		}
	}

	@Test
	void failsFastWhileTheDatabaseHangsAndRecoversWhenItReturns() throws Exception {
		long event = jdbc.sql("""
				INSERT INTO events (name, status, starts_at, seat_cap)
				VALUES ('Outage', 'ON_SALE', now() + interval '1 day', 4) RETURNING id""").query(Long.class).single();
		long seat = jdbc.sql("INSERT INTO seats (event_id, label) VALUES (:e, 'O1') RETURNING id").param("e", event)
			.query(Long.class).single();
		assertThat(probe("readiness").getStatusCode().value()).isEqualTo(200);

		DockerClientFactory.instance().client().pauseContainerCmd(POSTGRES.getContainerId()).exec();
		Thread.sleep(600); // pooled connections idle past Hikari's 500 ms bypass are validated before use

		long slowest = 0;
		for (int i = 0; i < 6; i++) {
			long started = System.nanoTime();
			ResponseEntity<String> answer = order(event, seat);
			long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
			slowest = Math.max(slowest, millis);
			assertThat(answer.getStatusCode().value()).as("order %d", i).isEqualTo(503);
			assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("1");
		}
		assertThat(slowest).as("slowest 503, ms").isLessThan(1000);

		long started = System.nanoTime();
		assertThat(order(event, seat).getStatusCode().value()).isEqualTo(503);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).as("refused by the open breaker")
			.isLessThan(Duration.ofMillis(100));

		await().atMost(Duration.ofSeconds(2)).until(() -> probe("readiness").getStatusCode().value() == 503);
		assertThat(probe("liveness").getStatusCode().value()).isEqualTo(200);

		DockerClientFactory.instance().client().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
		long returned = System.nanoTime();
		await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(200))
			.until(() -> order(event, seat).getStatusCode().value() == 201);
		assertThat(Duration.ofNanos(System.nanoTime() - returned)).as("recovery").isLessThan(Duration.ofSeconds(10));
		await().atMost(Duration.ofSeconds(5)).until(() -> probe("readiness").getStatusCode().value() == 200);
	}

	private ResponseEntity<String> order(long event, long seat) {
		return http.post().uri("http://localhost:" + apiPort + "/api/v1/orders")
			.header("Authorization", "Bearer " + TestTokens.access(1))
			.header("Content-Type", "application/json")
			.body("{\"eventId\":%d,\"seatIds\":[%d]}".formatted(event, seat))
			.retrieve().toEntity(String.class);
	}

	private ResponseEntity<String> probe(String name) {
		return http.get().uri("http://localhost:" + managementPort + "/actuator/health/" + name).retrieve()
			.toEntity(String.class);
	}

	private static boolean paused() {
		return Boolean.TRUE.equals(DockerClientFactory.instance().client().inspectContainerCmd(POSTGRES.getContainerId())
			.exec().getState().getPaused());
	}
}
