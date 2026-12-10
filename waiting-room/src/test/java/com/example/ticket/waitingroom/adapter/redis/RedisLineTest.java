package com.example.ticket.waitingroom.adapter.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ticket.waitingroom.TestcontainersConfiguration;
import com.example.ticket.waitingroom.domain.AddressFullException;
import com.example.ticket.waitingroom.domain.Place;

/** The line's rules in a real Redis; two RedisLine objects stand for two waiting-room instances. */
class RedisLineTest {

	private static StringRedisTemplate redis;

	@BeforeAll
	static void connect() {
		var container = TestcontainersConfiguration.REDIS;
		container.start();
		var connections = new LettuceConnectionFactory(container.getHost(), container.getMappedPort(6379));
		connections.afterPropertiesSet();
		connections.start();
		redis = new StringRedisTemplate(connections);
	}

	private final long event = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);

	@Test
	void joinsBeforeTheSaleAreRandomAndAheadOfEveryLaterArrival() {
		var line = line(1, Duration.ofMinutes(2));
		LongStream.rangeClosed(1, 30).forEach(c -> line.join(event, c, true, "10.0.0." + c));
		LongStream.rangeClosed(31, 35).forEach(c -> line.join(event, c, false, "10.0.0." + c));

		List<Long> early = LongStream.rangeClosed(1, 30).mapToObj(c -> ahead(line, c)).toList();
		assertThat(early).containsExactlyInAnyOrderElementsOf(LongStream.range(0, 30).boxed().toList())
			.isNotEqualTo(LongStream.range(0, 30).boxed().toList()); // 1 in 30! to fail by chance
		assertThat(LongStream.rangeClosed(31, 35).mapToObj(c -> ahead(line, c))).containsExactly(30L, 31L, 32L, 33L, 34L);
	}

	@Test
	void onceAdmissionStartedLateEarlyJoinsLineUpInOrder() {
		var line = line(1, Duration.ofMinutes(2));
		line.join(event, 1, true, "10.0.0." + 1);
		line.admit(event); // starts the pace, admits nobody yet
		line.join(event, 2, true, "10.0.0." + 2); // this instance has not heard that the sale opened
		line.join(event, 3, false, "10.0.0." + 3);
		assertThat(ahead(line, 2)).isEqualTo(1);
		assertThat(ahead(line, 3)).isEqualTo(2);
	}

	@Test
	void oneplacePerCustomerPerEvent() {
		var line = line(1, Duration.ofMinutes(2));
		var first = line.join(event, 1, true, "10.0.0." + 1);
		line.join(event, 2, true, "10.0.0." + 2);
		assertThat(line.join(event, 1, true, "10.0.0." + 1)).isEqualTo(line.find(event, 1).orElseThrow());
		assertThat(redis.opsForZSet().size("waiting-room:" + event + ":line")).isEqualTo(2);
		assertThat(first).isInstanceOf(Place.Waiting.class);
		assertThat(line.join(event + 1, 1, true, "10.0.0." + 1)).isEqualTo(new Place.Waiting(0)); // another Event, another line
	}

	@Test
	void admissionKeepsItsRateAcrossInstances() throws Exception {
		double rate = 20;
		var a = line(rate, Duration.ofMinutes(2));
		var b = line(rate, Duration.ofMinutes(2));
		LongStream.rangeClosed(1, 500).forEach(c -> a.join(event, c, false, "10.0.0." + c));

		long started = System.nanoTime();
		var runs = new ArrayList<CompletableFuture<Integer>>();
		for (var instance : List.of(a, b, a, b)) {
			runs.add(CompletableFuture.supplyAsync(() -> {
				int admitted = 0;
				while (System.nanoTime() - started < Duration.ofMillis(2000).toNanos()) {
					admitted += instance.admit(event);
					sleep(10);
				}
				return admitted;
			}));
		}
		int admitted = 0;
		for (var run : runs) {
			admitted += run.get();
		}
		double elapsed = (System.nanoTime() - started) / 1e9;

		long counted = LongStream.rangeClosed(1, 500).filter(c -> a.find(event, c).orElseThrow() instanceof Place.Admitted)
			.count();
		assertThat(counted).isEqualTo(admitted);
		assertThat((double) admitted).isLessThanOrEqualTo(rate * elapsed + 1).isGreaterThanOrEqualTo(rate * (elapsed - 0.5));
		assertThat(ahead(a, 500)).isEqualTo(500 - admitted - 1);
	}

	@Test
	void anIdleLineSavesUpOneSecondOfAdmissionsAtMost() {
		var line = line(5, Duration.ofMinutes(2));
		line.admit(event);
		sleep(1500);
		LongStream.rangeClosed(1, 50).forEach(c -> line.join(event, c, false, "10.0.0." + c));
		assertThat(line.admit(event)).isEqualTo(5);
		assertThat(line.admit(event)).isLessThanOrEqualTo(1); // only what refilled since the call before
	}

	@Test
	void admissionGoesInLineOrderAndLapses() {
		// 1/s also caps the bucket at one token, so a slow runner cannot admit two in one call
		var line = line(1, Duration.ofMillis(1500));
		line.join(event, 1, false, "10.0.0." + 1);
		line.join(event, 2, false, "10.0.0." + 2);
		line.admit(event);
		sleep(1100);
		assertThat(line.admit(event)).isEqualTo(1);
		assertThat(line.find(event, 1)).get().isInstanceOf(Place.Admitted.class);
		assertThat(line.join(event, 1, false, "10.0.0." + 1)).isInstanceOf(Place.Admitted.class); // joining again changes nothing
		assertThat(line.find(event, 2)).contains(new Place.Waiting(0));

		sleep(1600);
		assertThat(line.find(event, 1)).isEmpty();
		assertThat(line.join(event, 1, false, "10.0.0." + 1)).isInstanceOf(Place.Waiting.class); // out, so back of the line
	}

	@Test
	void anAdmissionLastsTheConfiguredTtlFromTheMomentItStarts() {
		var ttl = Duration.ofSeconds(7);
		var line = line(1, ttl);
		line.join(event, 1, false, "10.0.0." + 1);
		line.admit(event); // starts the pace, admits nobody yet
		sleep(1100);
		long before = redisTime();
		assertThat(line.admit(event)).isEqualTo(1);
		long after = redisTime();
		var until = ((Place.Admitted) line.find(event, 1).orElseThrow()).until().toEpochMilli(); // Redis TIME is in ms
		assertThat(until).isBetween(before + ttl.toMillis(), after + ttl.toMillis());
	}

	@Test
	void anAddressTakesItsPlacesAndNoMore() {
		var line = line(1, Duration.ofMinutes(2), 2);
		line.join(event, 1, true, "203.0.113.9");
		line.join(event, 2, false, "203.0.113.9");
		assertThatThrownBy(() -> line.join(event, 3, false, "203.0.113.9")).isInstanceOf(AddressFullException.class);
		assertThat(line.find(event, 3)).isEmpty();
		assertThat(line.join(event, 1, true, "203.0.113.9")).isEqualTo(line.find(event, 1).orElseThrow()); // its own
		assertThat(line.join(event, 3, false, "203.0.113.10")).isInstanceOf(Place.Waiting.class); // another address
		assertThat(line.join(event + 1, 3, false, "203.0.113.9")).isInstanceOf(Place.Waiting.class); // another Event
	}

	@Test
	void aPlaceStillCountsAgainstItsAddressAfterTheAdmissionLapses() {
		var line = line(1, Duration.ofMillis(1500), 1);
		line.join(event, 1, false, "203.0.113.9");
		line.admit(event);
		sleep(1100);
		assertThat(line.admit(event)).isEqualTo(1);
		sleep(1600);
		assertThat(line.find(event, 1)).isEmpty();
		assertThatThrownBy(() -> line.join(event, 2, false, "203.0.113.9")).isInstanceOf(AddressFullException.class);
		assertThat(line.join(event, 1, false, "203.0.113.9")).isInstanceOf(Place.Waiting.class); // back of the line
	}

	@Test
	void unknownCustomerHasNoPlace() {
		assertThat(line(1, Duration.ofMinutes(2)).find(event, 1)).isEmpty();
	}

	private static RedisLine line(double rate, Duration admissionTtl) {
		return line(rate, admissionTtl, 0);
	}

	private static RedisLine line(double rate, Duration admissionTtl, int placesPerAddress) {
		return new RedisLine(redis, rate, admissionTtl, Duration.ofMinutes(5), placesPerAddress);
	}

	private static long redisTime() {
		return redis.execute((RedisCallback<Long>) connection -> connection.serverCommands().time(TimeUnit.MILLISECONDS));
	}

	private long ahead(RedisLine line, long customer) {
		return ((Place.Waiting) line.find(event, customer).orElseThrow()).ahead();
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
