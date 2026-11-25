package com.example.ticket.identity.adapter.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.identity.domain.IssuedRefreshToken;
import com.example.ticket.identity.domain.RefreshTokens;

/**
 * Stores opaque refresh tokens as SHA-256 hashes grouped into bounded-lifetime families. Rotating locks the
 * family and token rows in PostgreSQL ({@code FOR UPDATE OF f, t}) with a bounded {@code lock_timeout} and
 * commits family revocation on reuse before returning empty.
 */
@Repository
class JdbcRefreshTokens implements RefreshTokens {

	private static final int TOKEN_BYTES = 32;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final JdbcClient jdbc;
	private final TransactionTemplate tx;
	private final double ttlSeconds;
	private final double maxFamilyTtlSeconds;

	JdbcRefreshTokens(JdbcClient jdbc, PlatformTransactionManager transactions,
			@Value("${identity.refresh-token-ttl}") Duration ttl,
			@Value("${identity.refresh-family-max-ttl}") Duration maxFamilyTtl) {
		if (!ttl.isPositive()) {
			throw new IllegalArgumentException("identity.refresh-token-ttl must be positive");
		}
		if (!maxFamilyTtl.isPositive() || maxFamilyTtl.compareTo(ttl) < 0) {
			throw new IllegalArgumentException("identity.refresh-family-max-ttl must be >= refresh-token-ttl");
		}
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.ttlSeconds = ttl.toMillis() / 1000.0;
		this.maxFamilyTtlSeconds = maxFamilyTtl.toMillis() / 1000.0;
	}

	@Override
	public IssuedRefreshToken issue(long customerId) {
		UUID familyId = UUID.randomUUID();
		String rawToken = newRawToken();
		jdbc.sql("""
				WITH family AS (
					INSERT INTO refresh_families (id, customer_id, expires_at)
					VALUES (:familyId, :customerId, now() + make_interval(secs => :maxFamilyTtl))
					RETURNING id, expires_at
				)
				INSERT INTO refresh_tokens (family_id, token_hash, expires_at)
				SELECT id, :hash, LEAST(now() + make_interval(secs => :ttl), expires_at)
				FROM family""")
			.param("familyId", familyId)
			.param("customerId", customerId)
			.param("hash", sha256(rawToken))
			.param("ttl", ttlSeconds)
			.param("maxFamilyTtl", maxFamilyTtlSeconds)
			.update();
		return new IssuedRefreshToken(familyId, rawToken);
	}

	@Override
	public Optional<RotatedRefreshToken> rotate(String rawToken) {
		if (rawToken == null || rawToken.isBlank()) {
			return Optional.empty();
		}
		String hash = sha256(rawToken);
		return tx.execute(status -> {
			jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
			var found = jdbc.sql("""
					SELECT t.id AS token_id,
					       f.id AS family_id,
					       f.customer_id,
					       f.revoked_at IS NOT NULL AS family_revoked,
					       f.expires_at <= now() AS family_expired,
					       t.used_at IS NOT NULL AS token_used,
					       t.expires_at <= now() AS token_expired
					FROM refresh_tokens t
					JOIN refresh_families f ON f.id = t.family_id
					WHERE t.token_hash = :hash
					FOR UPDATE OF f, t""")
				.param("hash", hash)
				.query((rs, rowNum) -> new StoredToken(rs.getLong("token_id"), rs.getObject("family_id", UUID.class),
						rs.getLong("customer_id"), rs.getBoolean("family_revoked"), rs.getBoolean("family_expired"),
						rs.getBoolean("token_used"), rs.getBoolean("token_expired")))
				.optional();
			if (found.isEmpty()) {
				return Optional.empty();
			}
			StoredToken token = found.get();
			if (token.familyRevoked()) {
				return Optional.empty();
			}
			// Check reuse before expiry so presenting an already-rotated token always revokes the active family.
			if (token.tokenUsed()) {
				revokeFamilyInternal(token.familyId());
				return Optional.empty();
			}
			if (token.familyExpired() || token.tokenExpired()) {
				return Optional.empty();
			}
			jdbc.sql("UPDATE refresh_tokens SET used_at = now() WHERE id = :tokenId")
				.param("tokenId", token.tokenId())
				.update();
			String nextRaw = newRawToken();
			jdbc.sql("""
					INSERT INTO refresh_tokens (family_id, token_hash, expires_at)
					SELECT f.id, :hash, LEAST(now() + make_interval(secs => :ttl), f.expires_at)
					FROM refresh_families f
					WHERE f.id = :familyId""")
				.param("familyId", token.familyId())
				.param("hash", sha256(nextRaw))
				.param("ttl", ttlSeconds)
				.update();
			return Optional.of(new RotatedRefreshToken(token.customerId(), token.familyId(), nextRaw));
		});
	}

	@Override
	public boolean isFamilyActive(UUID familyId) {
		if (familyId == null) {
			return false;
		}
		return jdbc.sql("""
				SELECT EXISTS (
					SELECT 1 FROM refresh_families
					WHERE id = :familyId AND revoked_at IS NULL AND expires_at > now()
				)""")
			.param("familyId", familyId)
			.query(Boolean.class)
			.single();
	}

	@Override
	public void revokeByToken(String rawToken) {
		if (rawToken == null || rawToken.isBlank()) {
			return;
		}
		jdbc.sql("""
				UPDATE refresh_families
				SET revoked_at = now()
				WHERE id = (SELECT family_id FROM refresh_tokens WHERE token_hash = :hash)
				  AND revoked_at IS NULL""")
			.param("hash", sha256(rawToken))
			.update();
	}

	@Override
	public void revokeFamily(UUID familyId) {
		if (familyId == null) {
			return;
		}
		revokeFamilyInternal(familyId);
	}

	private void revokeFamilyInternal(UUID familyId) {
		jdbc.sql("UPDATE refresh_families SET revoked_at = now() WHERE id = :familyId AND revoked_at IS NULL")
			.param("familyId", familyId)
			.update();
	}

	private static String newRawToken() {
		byte[] bytes = new byte[TOKEN_BYTES];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static String sha256(String rawToken) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private record StoredToken(long tokenId, UUID familyId, long customerId, boolean familyRevoked,
			boolean familyExpired, boolean tokenUsed, boolean tokenExpired) {
	}
}
