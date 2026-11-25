package com.example.ticket.identity.adapter.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.IssuedRefreshToken;
import com.example.ticket.identity.domain.RefreshTokens;

/**
 * Stores opaque refresh tokens as SHA-256 hashes grouped into families. Rotating locks the family and token rows
 * in PostgreSQL ({@code FOR UPDATE OF f, t}) and commits family revocation on reuse before returning.
 */
@Repository
class JdbcRefreshTokens implements RefreshTokens {

	private static final int TOKEN_BYTES = 32;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final JdbcClient jdbc;
	private final TransactionTemplate tx;
	private final double ttlSeconds;

	JdbcRefreshTokens(JdbcClient jdbc, PlatformTransactionManager transactions,
			@Value("${identity.refresh-token-ttl}") Duration ttl) {
		if (!ttl.isPositive()) {
			throw new IllegalArgumentException("identity.refresh-token-ttl must be positive");
		}
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.ttlSeconds = ttl.toMillis() / 1000.0;
	}

	@Override
	public IssuedRefreshToken issue(long customerId) {
		UUID familyId = UUID.randomUUID();
		String rawToken = newRawToken();
		jdbc.sql("""
				WITH family AS (
					INSERT INTO refresh_families (id, customer_id)
					VALUES (:familyId, :customerId)
					RETURNING id
				)
				INSERT INTO refresh_tokens (family_id, token_hash, expires_at)
				SELECT id, :hash, now() + make_interval(secs => :ttl)
				FROM family""")
			.param("familyId", familyId)
			.param("customerId", customerId)
			.param("hash", sha256(rawToken))
			.param("ttl", ttlSeconds)
			.update();
		return new IssuedRefreshToken(familyId, rawToken);
	}

	@Override
	public RotationResult rotate(String rawToken) {
		if (rawToken == null || rawToken.isBlank()) {
			return new RotationResult.Invalid();
		}
		String hash = sha256(rawToken);
		return tx.execute(status -> {
			var found = jdbc.sql("""
					SELECT t.id AS token_id,
					       f.id AS family_id,
					       f.customer_id,
					       f.revoked_at IS NOT NULL AS family_revoked,
					       t.used_at IS NOT NULL AS token_used,
					       t.expires_at <= now() AS token_expired
					FROM refresh_tokens t
					JOIN refresh_families f ON f.id = t.family_id
					WHERE t.token_hash = :hash
					FOR UPDATE OF f, t""")
				.param("hash", hash)
				.query((rs, rowNum) -> new StoredToken(rs.getLong("token_id"), rs.getObject("family_id", UUID.class),
						rs.getLong("customer_id"), rs.getBoolean("family_revoked"), rs.getBoolean("token_used"),
						rs.getBoolean("token_expired")))
				.optional();
			if (found.isEmpty()) {
				return new RotationResult.Invalid();
			}
			StoredToken token = found.get();
			if (token.familyRevoked()) {
				return new RotationResult.Invalid();
			}
			// Check reuse before expiry so presenting an already-rotated token always revokes the active family.
			if (token.tokenUsed()) {
				revokeFamilyInternal(token.familyId());
				return new RotationResult.Reused();
			}
			if (token.tokenExpired()) {
				return new RotationResult.Invalid();
			}
			int marked = jdbc.sql("UPDATE refresh_tokens SET used_at = now() WHERE id = :tokenId AND used_at IS NULL")
				.param("tokenId", token.tokenId())
				.update();
			if (marked != 1) {
				revokeFamilyInternal(token.familyId());
				return new RotationResult.Reused();
			}
			String nextRaw = newRawToken();
			jdbc.sql("""
					INSERT INTO refresh_tokens (family_id, token_hash, expires_at)
					VALUES (:familyId, :hash, now() + make_interval(secs => :ttl))""")
				.param("familyId", token.familyId())
				.param("hash", sha256(nextRaw))
				.param("ttl", ttlSeconds)
				.update();
			return jdbc.sql("SELECT id, email, password_hash, full_name, role FROM customers WHERE id = :id")
				.param("id", token.customerId())
				.query(Customer.class)
				.optional()
				.<RotationResult>map(customer -> new RotationResult.Rotated(customer, token.familyId(), nextRaw))
				.orElseGet(RotationResult.Invalid::new);
		});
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

	private record StoredToken(long tokenId, UUID familyId, long customerId, boolean familyRevoked, boolean tokenUsed,
			boolean tokenExpired) {
	}
}
