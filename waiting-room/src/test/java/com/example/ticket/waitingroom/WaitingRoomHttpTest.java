package com.example.ticket.waitingroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.testcontainers.DockerClientFactory;

import com.example.ticket.events.EventSnapshot;
import com.example.ticket.waitingroom.domain.GatedEvents;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;

import io.micrometer.core.instrument.MeterRegistry;

/** The Waiting Room end to end: Event snapshots from Kafka, the line in Redis, admission tokens over HTTP. */
@SpringBootTest(properties = { "waiting-room.admissions-per-second=20", "waiting-room.places-per-address=1" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WaitingRoomHttpTest {

	private static final AtomicLong ids = new AtomicLong(1000);

	@DynamicPropertySource
	static void identity(DynamicPropertyRegistry registry) {
		registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> TestTokens.jwksUri);
	}

	@Autowired
	MockMvcTester mvc;

	@Autowired
	KafkaTemplate<String, String> kafka;

	@Autowired
	GatedEvents events;

	@Autowired
	MeterRegistry meters;

	@Test
	void admittedCustomerGetsATokenBoundToItAndTheEvent() throws Exception {
		long event = publish(EventSnapshot.Status.ON_SALE, true);
		var joined = join(7, event);
		assertThat(joined).hasStatus(202);
		assertThat(json(joined, "$.status")).isIn("WAITING", "ADMITTED");

		var admitted = await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
			.until(() -> poll(7, event).exchange(), r -> r.getResponse().getStatus() == 200
					&& "ADMITTED".equals(json(r, "$.status")));
		assertThat(admitted.getResponse().getHeader("Retry-After")).isNull();
		assertThat(meters.get("waiting_room.admissions").counter().count()).isGreaterThanOrEqualTo(1); // dashboard
		assertThat(JsonPath.<Object>read(body(admitted), "$")).asString().doesNotContain("position");

		SignedJWT token = SignedJWT.parse(json(admitted, "$.admissionToken"));
		var jwks = mvc.get().uri("/.well-known/jwks.json").exchange();
		assertThat(jwks).hasStatus(200);
		RSAKey key = (RSAKey) JWKSet.parse(body(jwks)).getKeys().getFirst();
		assertThat(key.isPrivate()).isFalse();
		assertThat(token.verify(new RSASSAVerifier(key))).isTrue();
		var claims = token.getJWTClaimsSet();
		assertThat(claims.getSubject()).isEqualTo("7");
		assertThat(claims.getLongClaim("eventId")).isEqualTo(event);
		assertThat(claims.getStringClaim("tokenType")).isEqualTo("ADMISSION");
		assertThat(claims.getIssuer()).isEqualTo("http://waiting-room:8080");
		assertThat(claims.getExpirationTime().toInstant())
			.isEqualTo(Instant.parse(json(admitted, "$.admissionExpiresAt")))
			.isBetween(Instant.now().plusSeconds(60), Instant.now().plusSeconds(121));
	}

	@Test
	void waitingCustomerIsToldItsPlaceAndWhenToAskAgain() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		var first = join(1, event);
		assertThat(first).hasStatus(202);
		assertThat(json(first, "$.status")).isEqualTo("WAITING");
		assertThat(first.getResponse().getHeader("Retry-After")).isNotNull();
		join(2, event);
		var polled = poll(1, event).exchange();
		assertThat(polled).hasStatus(200);
		assertThat(JsonPath.<Integer>read(body(polled), "$.position")).isBetween(0, 1);
		assertThat(Integer.parseInt(polled.getResponse().getHeader("Retry-After"))).isBetween(1, 5);
	}

	@Test
	void joiningAgainKeepsThePlace() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		for (long c = 1; c <= 5; c++) {
			join(c, event);
		}
		Integer before = JsonPath.read(body(poll(3, event).exchange()), "$.position");
		assertThat(join(3, event)).hasStatus(202);
		assertThat(JsonPath.<Integer>read(body(join(3, event)), "$.position")).isEqualTo(before);
		// before the sale a new place is random: anywhere among the six
		assertThat(JsonPath.<Integer>read(body(join(6, event)), "$.position")).isBetween(0, 5);
	}

	@Test
	void anAddressHoldsOnePlaceAndIsToldSo() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		assertThat(join(1, event, "203.0.113.9")).hasStatus(202);
		var refused = join(2, event, "203.0.113.9");
		assertThat(refused).hasStatus(409);
		assertThat(refused.getResponse().getHeader("Retry-After")).isNull(); // trying again never helps
		assertThat(poll(2, event)).hasStatus(404);
		assertThat(join(1, event, "203.0.113.9")).hasStatus(202); // its own place, unchanged
	}

	@Test
	void eventThatIsNotGatedHasNoWaitingRoom() {
		long open = publish(EventSnapshot.Status.ON_SALE, false);
		assertThat(join(1, open)).hasStatus(404);
		assertThat(join(1, Long.MAX_VALUE)).hasStatus(404);
	}

	@Test
	void cancelledEventClosesItsWaitingRoom() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		assertThat(join(1, event)).hasStatus(202);
		send(event, 2, EventSnapshot.Status.CANCELLED, true);
		await().atMost(Duration.ofSeconds(20)).until(() -> events.stage(event).isEmpty());
		assertThat(join(2, event)).hasStatus(404);
	}

	@Test
	void customerThatNeverJoinedIsNotFound() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		assertThat(poll(1, event)).hasStatus(404);
	}

	@Test
	void customerTokenIsRequired() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		assertThat(mvc.post().uri("/api/v1/events/{id}/waiting-room", event)).hasStatus(401);
		assertThat(mvc.get().uri("/api/v1/events/{id}/waiting-room", event)).hasStatus(401);
	}

	@Test
	void redisDownFailsClosed() {
		long event = publish(EventSnapshot.Status.UPCOMING, true);
		var docker = DockerClientFactory.instance().client();
		docker.pauseContainerCmd(TestcontainersConfiguration.REDIS.getContainerId()).exec();
		try {
			long started = System.nanoTime();
			var join = join(1, event);
			assertThat(join).hasStatus(503);
			assertThat(join.getResponse().getHeader("Retry-After")).isEqualTo("1");
			assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
			assertThat(poll(1, event)).hasStatus(503);
		}
		finally {
			docker.unpauseContainerCmd(TestcontainersConfiguration.REDIS.getContainerId()).exec();
		}
		await().atMost(Duration.ofSeconds(10)).until(() -> join(1, event).getResponse().getStatus() == 202);
	}

	/** Publishes a snapshot of a new Event and waits until this instance knows it. */
	private long publish(EventSnapshot.Status status, boolean gated) {
		long event = ids.incrementAndGet();
		send(event, 1, status, gated);
		await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
			.until(() -> events.stage(event).isPresent() == (gated && status != EventSnapshot.Status.CANCELLED));
		return event;
	}

	private void send(long event, long version, EventSnapshot.Status status, boolean gated) {
		var snapshot = new EventSnapshot(event, version, "Hot " + event, null, null, "Arena", null,
				Instant.now().plus(Duration.ofDays(1)), Instant.now().plus(Duration.ofDays(1).plusHours(3)), status, 4,
				10, 0, gated, List.of());
		kafka.send("ticket.sales.events.v1", Long.toString(event), EventSnapshot.toJson(snapshot)).join();
	}

	/** Every Customer from an address of its own, as the gateway's X-Forwarded-For says. */
	private MvcTestResult join(long customer, long event) {
		return join(customer, event, "10.1.0." + customer);
	}

	private MvcTestResult join(long customer, long event, String address) {
		return mvc.post().uri("/api/v1/events/{id}/waiting-room", event).header("Authorization", TestTokens.customer(customer))
			.header("X-Forwarded-For", address)
			.exchange();
	}

	private MockMvcTester.MockMvcRequestBuilder poll(long customer, long event) {
		return mvc.get().uri("/api/v1/events/{id}/waiting-room", event).header("Authorization", TestTokens.customer(customer));
	}

	private static String json(MvcTestResult result, String path) {
		return JsonPath.read(body(result), path).toString();
	}

	private static String body(MvcTestResult result) {
		try {
			return result.getResponse().getContentAsString();
		}
		catch (java.io.UnsupportedEncodingException e) {
			throw new IllegalStateException(e);
		}
	}
}
