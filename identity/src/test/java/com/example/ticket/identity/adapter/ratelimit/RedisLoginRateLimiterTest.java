package com.example.ticket.identity.adapter.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.example.ticket.identity.domain.LoginTarget;
import com.example.ticket.identity.domain.RateLimiterUnavailableException;

/** Verifies fail-closed behaviour when Redis is unreachable and guards configuration bounds. */
class RedisLoginRateLimiterTest {

	@Test
	void failsClosedWhenRedisIsUnreachable() {
		var brokenRedis = new StringRedisTemplate() {

			@Override
			public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
				throw new RedisConnectionFailureException("redis down");
			}
		};
		var limiter = new RedisLoginRateLimiter(brokenRedis, 10, Duration.ofMinutes(1));
		var target = new LoginTarget("alice@example.com", "203.0.113.1");

		assertThatThrownBy(() -> limiter.checkAllowed(target))
			.isInstanceOf(RateLimiterUnavailableException.class);
		assertThatThrownBy(() -> limiter.recordFailure(target))
			.isInstanceOf(RateLimiterUnavailableException.class);
	}

	@Test
	void rejectsNonPositiveConfiguration() {
		var redis = new StringRedisTemplate();
		assertThatThrownBy(() -> new RedisLoginRateLimiter(redis, 0, Duration.ofMinutes(1)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RedisLoginRateLimiter(redis, 10, Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(new RedisLoginRateLimiter(redis, 10, Duration.ofMinutes(1))).isNotNull();
	}
}
