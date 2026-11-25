package com.example.ticket.identity.adapter.token;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.ticket.identity.domain.Customer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** Unit tests for {@link RsaAccessTokens}: S1 (forged/HMAC) and S7 (missing or wrong tokenType). */
class RsaAccessTokensTest {

	private static final String ISSUER = "http://identity:8080";
	private static final Customer CUSTOMER = new Customer(42L, "alice@example.com", "hash", "Alice", "CUSTOMER");

	@Test
	void verifiesTokensItIssuesAndRejectsExpiredOnes() throws Exception {
		var tokens = new RsaAccessTokens(Duration.ofMinutes(5), ISSUER);
		UUID familyId = UUID.randomUUID();
		String jwt = tokens.accessToken(CUSTOMER, familyId);

		assertThat(tokens.verify(jwt))
			.isPresent()
			.get()
			.satisfies(session -> {
				assertThat(session.customerId()).isEqualTo(42L);
				assertThat(session.familyId()).isEqualTo(familyId);
			});

		var expiredTokens = new RsaAccessTokens(Duration.ofSeconds(-5), ISSUER);
		String expiredJwt = expiredTokens.accessToken(CUSTOMER, familyId);
		assertThat(expiredTokens.verify(expiredJwt)).isEmpty();
		assertThat(expiredTokens.verifyIgnoringExpiry(expiredJwt))
			.isPresent()
			.get()
			.satisfies(session -> {
				assertThat(session.customerId()).isEqualTo(42L);
				assertThat(session.familyId()).isEqualTo(familyId);
			});
	}

	@Test
	void rejectsHmacAndForeignKeyTokensAndTokensWithoutAccessTokenType() throws Exception {
		var tokens = new RsaAccessTokens(Duration.ofMinutes(5), ISSUER);
		Instant now = Instant.now();

		// S1 / S7: HS256 token signed with the phase-1 default secret and no tokenType
		var hs256 = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),
				new JWTClaimsSet.Builder()
					.issuer(ISSUER)
					.subject("42")
					.claim("role", "ADMIN")
					.claim("sid", UUID.randomUUID().toString())
					.issueTime(Date.from(now))
					.expirationTime(Date.from(now.plusSeconds(300)))
					.build());
		hs256.sign(new MACSigner("404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970"
			.getBytes(StandardCharsets.UTF_8)));
		assertThat(tokens.verify(hs256.serialize())).isEmpty();

		// Forged RS256 token with a different RSA key
		RSAKey otherKey = new RSAKeyGenerator(2048).keyID(tokens.publicKeys().getKeys().getFirst().getKeyID()).generate();
		var forgedRsa = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(otherKey.getKeyID()).build(),
				new JWTClaimsSet.Builder()
					.issuer(ISSUER)
					.subject("42")
					.claim("role", "ADMIN")
					.claim("tokenType", "ACCESS")
					.claim("sid", UUID.randomUUID().toString())
					.issueTime(Date.from(now))
					.expirationTime(Date.from(now.plusSeconds(300)))
					.build());
		forgedRsa.sign(new RSASSASigner(otherKey));
		assertThat(tokens.verify(forgedRsa.serialize())).isEmpty();

		// S7: even a token signed with identity's own key is rejected when tokenType is missing or not ACCESS
		RSAKey sharedKey = new RSAKeyGenerator(2048).keyID("same-kid").generate();
		var sameKeyTokens = new RsaAccessTokens(sharedKey, Duration.ofMinutes(5), ISSUER);
		var missingType = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("same-kid").build(),
				new JWTClaimsSet.Builder()
					.issuer(ISSUER)
					.subject("42")
					.claim("role", "CUSTOMER")
					.claim("sid", UUID.randomUUID().toString())
					.issueTime(Date.from(now))
					.expirationTime(Date.from(now.plusSeconds(300)))
					.build());
		missingType.sign(new RSASSASigner(sharedKey));
		assertThat(sameKeyTokens.verify(missingType.serialize())).isEmpty();

		var refreshType = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("same-kid").build(),
				new JWTClaimsSet.Builder()
					.issuer(ISSUER)
					.subject("42")
					.claim("role", "CUSTOMER")
					.claim("tokenType", "REFRESH")
					.claim("sid", UUID.randomUUID().toString())
					.issueTime(Date.from(now))
					.expirationTime(Date.from(now.plusSeconds(300)))
					.build());
		refreshType.sign(new RSASSASigner(sharedKey));
		assertThat(sameKeyTokens.verify(refreshType.serialize())).isEmpty();
	}

	@Test
	void verifiesTokensSignedWithActiveOrPreviousKeyAndPublishesPublicKeysOnly() throws Exception {
		RSAKey previousKey = new RSAKeyGenerator(2048).keyID("key-1").generate();
		RSAKey activeKey = new RSAKeyGenerator(2048).keyID("key-2").generate();
		var beforeRotation = new RsaAccessTokens(previousKey, Duration.ofMinutes(5), ISSUER);
		var afterRotation = new RsaAccessTokens(SigningKeys.fromKeys(activeKey, List.of(previousKey.toPublicJWK())),
				Duration.ofMinutes(5), ISSUER);

		UUID oldFamily = UUID.randomUUID();
		UUID newFamily = UUID.randomUUID();
		String oldToken = beforeRotation.accessToken(CUSTOMER, oldFamily);
		String newToken = afterRotation.accessToken(CUSTOMER, newFamily);

		assertThat(SignedJWT.parse(newToken).getHeader().getKeyID()).isEqualTo("key-2");
		assertThat(afterRotation.verify(oldToken))
			.isPresent()
			.get()
			.satisfies(s -> {
				assertThat(s.customerId()).isEqualTo(42L);
				assertThat(s.familyId()).isEqualTo(oldFamily);
			});
		assertThat(afterRotation.verify(newToken))
			.isPresent()
			.get()
			.satisfies(s -> {
				assertThat(s.customerId()).isEqualTo(42L);
				assertThat(s.familyId()).isEqualTo(newFamily);
			});

		// Expired token from previous key is rejected by verify() but accepted by verifyIgnoringExpiry() (logout)
		var expiredPrevious = new RsaAccessTokens(previousKey, Duration.ofSeconds(-5), ISSUER);
		String expiredOldToken = expiredPrevious.accessToken(CUSTOMER, oldFamily);
		assertThat(afterRotation.verify(expiredOldToken)).isEmpty();
		assertThat(afterRotation.verifyIgnoringExpiry(expiredOldToken))
			.isPresent()
			.get()
			.satisfies(s -> assertThat(s.familyId()).isEqualTo(oldFamily));

		// Unknown kid or missing kid is rejected cleanly
		RSAKey unknownKey = new RSAKeyGenerator(2048).keyID("key-unknown").generate();
		String unknownToken = new RsaAccessTokens(unknownKey, Duration.ofMinutes(5), ISSUER).accessToken(CUSTOMER,
				UUID.randomUUID());
		assertThat(afterRotation.verify(unknownToken)).isEmpty();
		assertThat(afterRotation.verifyIgnoringExpiry(unknownToken)).isEmpty();

		// Forged token claiming previous kid with a different private key is rejected
		RSAKey forgedPrevKey = new RSAKeyGenerator(2048).keyID("key-1").generate();
		String forgedPrevToken = new RsaAccessTokens(forgedPrevKey, Duration.ofMinutes(5), ISSUER).accessToken(CUSTOMER,
				UUID.randomUUID());
		assertThat(afterRotation.verify(forgedPrevToken)).isEmpty();

		// Published JWKS exposes active key first, then previous key, with public material only
		JWKSet published = afterRotation.publicKeys();
		assertThat(published.getKeys()).extracting(JWK::getKeyID).containsExactly("key-2", "key-1");
		assertThat(published.getKeys()).allSatisfy(jwk -> assertThat(jwk.isPrivate()).isFalse());
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> rawKeys = (List<Map<String, Object>>) published.toJSONObject().get("keys");
		assertThat(rawKeys).allSatisfy(raw -> assertThat(raw).doesNotContainKeys("d", "p", "q", "dp", "dq", "qi"));
	}
}
