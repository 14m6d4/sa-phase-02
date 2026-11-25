package com.example.ticket.identity.adapter.ratelimit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import com.example.ticket.identity.domain.LoginRateLimiter;
import com.example.ticket.identity.domain.LoginTarget;
import com.example.ticket.identity.domain.RateLimiterUnavailableException;
import com.example.ticket.identity.domain.TooManyLoginAttemptsException;

/**
 * Sliding-window failed-login rate limiter backed by Redis ZSETs (#32, ADR 0002). Uses Redis {@code TIME} so all
 * identity instances share one clock, caps each window at {@code maxFailures} failures per account or client IP,
 * and fails closed when Redis is unreachable.
 */
@Component
class RedisLoginRateLimiter implements LoginRateLimiter {

	private static final String ACCOUNT_PREFIX = "identity:login-failures:account:";
	private static final String IP_PREFIX = "identity:login-failures:ip:";
	private static final String MODE_CHECK = "0";
	private static final String MODE_RECORD = "1";

	/**
	 * Evaluates every key in one atomic Redis call using server {@code TIME}. When {@code ARGV[3] == '1'}, each
	 * non-saturated key still records the failure even if another key already reached the limit, preventing
	 * concurrent attacks against one account from bypassing the IP counter (and vice versa). Returns 0 when
	 * allowed, or milliseconds until the oldest failure in the limiting window expires.
	 */
	private static final DefaultRedisScript<Long> SLIDING_WINDOW = new DefaultRedisScript<>("""
			local windowMs = tonumber(ARGV[1])
			local limit = tonumber(ARGV[2])
			local record = ARGV[3] == '1'
			local member = ARGV[4]
			local t = redis.call('TIME')
			local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
			local cutoff = nowMs - windowMs
			local retryMs = 0
			for i = 1, #KEYS do
				redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', cutoff)
				if redis.call('ZCARD', KEYS[i]) >= limit then
					local oldest = redis.call('ZRANGE', KEYS[i], 0, 0, 'WITHSCORES')
					local wait = (#oldest >= 2) and ((tonumber(oldest[2]) + windowMs) - nowMs) or 1000
					if wait < 1 then wait = 1 end
					if wait > retryMs then retryMs = wait end
				elseif record then
					redis.call('ZADD', KEYS[i], nowMs, member)
					redis.call('PEXPIRE', KEYS[i], windowMs)
				end
			end
			return retryMs""", Long.class);

	private final StringRedisTemplate redis;
	private final int maxFailures;
	private final long windowMs;

	RedisLoginRateLimiter(StringRedisTemplate redis,
			@Value("${identity.login-rate-limit.max-failures}") int maxFailures,
			@Value("${identity.login-rate-limit.window}") Duration window) {
		if (maxFailures <= 0) {
			throw new IllegalArgumentException("identity.login-rate-limit.max-failures must be positive");
		}
		if (!window.isPositive()) {
			throw new IllegalArgumentException("identity.login-rate-limit.window must be positive");
		}
		this.redis = redis;
		this.maxFailures = maxFailures;
		this.windowMs = window.toMillis();
	}

	@Override
	public void checkAllowed(LoginTarget target) {
		execute(target, MODE_CHECK, "");
	}

	@Override
	public void recordFailure(LoginTarget target) {
		execute(target, MODE_RECORD, UUID.randomUUID().toString());
	}

	private void execute(LoginTarget target, String mode, String member) {
		List<String> keys = new ArrayList<>(2);
		keys.add(ACCOUNT_PREFIX + target.account());
		if (target.clientIp() != null) {
			keys.add(IP_PREFIX + target.clientIp());
		}
		Long retryMs;
		try {
			retryMs = redis.execute(SLIDING_WINDOW, keys, Long.toString(windowMs), Integer.toString(maxFailures), mode,
					member);
		}
		catch (DataAccessException e) {
			throw new RateLimiterUnavailableException();
		}
		if (retryMs == null) {
			throw new RateLimiterUnavailableException();
		}
		if (retryMs > 0) {
			throw new TooManyLoginAttemptsException((retryMs + 999L) / 1000L);
		}
	}
}
