package com.example.ticket.waitingroom.adapter.redis;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import com.example.ticket.waitingroom.domain.AddressFullException;
import com.example.ticket.waitingroom.domain.Line;
import com.example.ticket.waitingroom.domain.Place;
import com.example.ticket.waitingroom.domain.WaitingRoomUnavailableException;

/**
 * The line of each Gated Event in Redis (#18): ephemeral shared state, no business data. Per Event:
 * <ul>
 * <li>{@code line}, a sorted set of waiting Customers by place. A place taken before the sale opens is random below
 * {@link #IN_ORDER}; later places are {@code IN_ORDER + n} in order of arrival, so every random place comes
 * first.</li>
 * <li>{@code admitted}, a sorted set of admitted Customers by the end of their Admission (epoch ms).</li>
 * <li>{@code address:<ip>}, the set of Customers that took a place from that client address (#18, bot share): at
 * most {@code waiting-room.places-per-address} of them, 0 for no limit.</li>
 * <li>{@code seq}, the arrival counter, and {@code pace}, the token bucket of the Admission rate. Once {@code pace}
 * exists Admission has started, and every new place is in order of arrival even if this instance has not yet heard
 * that the sale opened.</li>
 * </ul>
 * Each operation is one Lua script on Redis {@code TIME}, so all instances share one clock and one line. Any Redis
 * failure is {@link WaitingRoomUnavailableException}: the Waiting Room fails closed.
 */
@Component
class RedisLine implements Line {

	/** 2^50: above every random place, and {@code IN_ORDER + n} stays exact as a double score. */
	static final long IN_ORDER = 1L << 50;

	private static final String NOW = """
			local t = redis.call('TIME')
			local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
			""";

	/**
	 * KEYS: line, admitted, seq, pace, address. ARGV: customer, random place or '' (in order), key ttl ms, IN_ORDER,
	 * places per address (0: no limit). {-2, 0} when the address has no place left.
	 */
	private static final DefaultRedisScript<List> JOIN = new DefaultRedisScript<>(NOW + """
			redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
			local untilMs = redis.call('ZSCORE', KEYS[2], ARGV[1])
			if untilMs then return {1, tonumber(untilMs)} end
			local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
			if not rank then
				local limit = tonumber(ARGV[5])
				if limit > 0 and redis.call('SISMEMBER', KEYS[5], ARGV[1]) == 0 then
					if redis.call('SCARD', KEYS[5]) >= limit then return {-2, 0} end
					redis.call('SADD', KEYS[5], ARGV[1])
				end
				local place = ARGV[2]
				if place == '' or redis.call('EXISTS', KEYS[4]) == 1 then
					place = string.format('%.0f', tonumber(ARGV[4]) + redis.call('INCR', KEYS[3]))
				end
				redis.call('ZADD', KEYS[1], place, ARGV[1])
				rank = redis.call('ZRANK', KEYS[1], ARGV[1])
				for i = 1, #KEYS do redis.call('PEXPIRE', KEYS[i], ARGV[3]) end
			end
			return {0, rank}""", List.class);

	/** KEYS: line, admitted. ARGV: customer. Read only. */
	private static final DefaultRedisScript<List> FIND = new DefaultRedisScript<>(NOW + """
			local untilMs = redis.call('ZSCORE', KEYS[2], ARGV[1])
			if untilMs and tonumber(untilMs) > now then return {1, tonumber(untilMs)} end
			local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
			if rank then return {0, rank} end
			return {-1, 0}""", List.class);

	/**
	 * KEYS: line, admitted, pace. ARGV: admissions per second, burst, Admission ttl ms, key ttl ms. The bucket starts
	 * empty and refills at the rate up to the burst; each call admits as many whole tokens as it holds.
	 */
	private static final DefaultRedisScript<Long> ADMIT = new DefaultRedisScript<>(NOW + """
			redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
			local pace = redis.call('HMGET', KEYS[3], 'tokens', 'at')
			local tokens = tonumber(pace[1]) or 0
			local at = tonumber(pace[2]) or now
			tokens = math.min(tonumber(ARGV[2]), tokens + math.max(0, now - at) * tonumber(ARGV[1]) / 1000)
			local admitted = 0
			local n = math.floor(tokens)
			if n > 0 then
				local popped = redis.call('ZPOPMIN', KEYS[1], n)
				local untilMs = string.format('%.0f', now + tonumber(ARGV[3]))
				for i = 1, #popped, 2 do
					redis.call('ZADD', KEYS[2], untilMs, popped[i])
					admitted = admitted + 1
				end
				tokens = tokens - admitted
			end
			redis.call('HSET', KEYS[3], 'tokens', string.format('%.6f', tokens), 'at', string.format('%.0f', now))
			for i = 1, #KEYS do redis.call('PEXPIRE', KEYS[i], ARGV[4]) end
			return admitted""", Long.class);

	private final StringRedisTemplate redis;
	private final String admissionsPerSecond;
	private final String burst;
	private final String admissionTtlMs;
	private final String keyTtlMs;
	private final String placesPerAddress;

	RedisLine(StringRedisTemplate redis, @Value("${waiting-room.admissions-per-second}") double admissionsPerSecond,
			@Value("${waiting-room.admission-ttl}") Duration admissionTtl,
			@Value("${waiting-room.key-ttl}") Duration keyTtl,
			@Value("${waiting-room.places-per-address}") int placesPerAddress) {
		if (!(admissionsPerSecond > 0)) {
			throw new IllegalArgumentException("waiting-room.admissions-per-second must be positive");
		}
		if (placesPerAddress < 0) {
			throw new IllegalArgumentException("waiting-room.places-per-address must be 0 (no limit) or positive");
		}
		this.placesPerAddress = Integer.toString(placesPerAddress);
		this.redis = redis;
		this.admissionsPerSecond = Double.toString(admissionsPerSecond);
		// one second of Admissions at most, at least one, so a slow rate still admits
		this.burst = Double.toString(Math.max(1, admissionsPerSecond));
		this.admissionTtlMs = Long.toString(admissionTtl.toMillis());
		this.keyTtlMs = Long.toString(keyTtl.toMillis());
	}

	@Override
	public Place join(long eventId, long customerId, boolean beforeSale, String address) {
		String randomPlace = beforeSale ? Long.toString(ThreadLocalRandom.current().nextLong(IN_ORDER)) : "";
		List<?> reply = run(JOIN, keys(eventId, "line", "admitted", "seq", "pace", "address:" + address),
				Long.toString(customerId), randomPlace, keyTtlMs, Long.toString(IN_ORDER), placesPerAddress);
		if (((Number) reply.get(0)).longValue() == -2) {
			throw new AddressFullException();
		}
		return place(reply).orElseThrow();
	}

	@Override
	public Optional<Place> find(long eventId, long customerId) {
		return place(run(FIND, keys(eventId, "line", "admitted"), Long.toString(customerId)));
	}

	@Override
	public int admit(long eventId) {
		Long admitted = run(ADMIT, keys(eventId, "line", "admitted", "pace"), admissionsPerSecond, burst,
				admissionTtlMs, keyTtlMs);
		return admitted.intValue();
	}

	private <T> T run(DefaultRedisScript<T> script, List<String> keys, String... args) {
		T result;
		try {
			result = redis.execute(script, keys, (Object[]) args);
		}
		catch (DataAccessException e) {
			throw new WaitingRoomUnavailableException(e);
		}
		if (result == null) {
			throw new WaitingRoomUnavailableException();
		}
		return result;
	}

	/** {1, until ms} admitted, {0, rank} waiting, {-1, 0} no place. */
	private static Optional<Place> place(List<?> reply) {
		long kind = ((Number) reply.get(0)).longValue();
		long value = ((Number) reply.get(1)).longValue();
		if (kind == 1) {
			return Optional.of(new Place.Admitted(Instant.ofEpochMilli(value)));
		}
		return kind == 0 ? Optional.of(new Place.Waiting(value)) : Optional.empty();
	}

	private static List<String> keys(long eventId, String... names) {
		return Arrays.stream(names).map(name -> "waiting-room:" + eventId + ":" + name).toList();
	}
}
