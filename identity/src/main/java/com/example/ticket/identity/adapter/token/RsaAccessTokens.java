package com.example.ticket.identity.adapter.token;

import java.io.IOException;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.ticket.identity.domain.AuthenticatedSession;
import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.TokenIssuer;
import com.example.ticket.identity.domain.TokenVerifier;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Signs access tokens with the active RS256 key, verifies them locally against the active and previous keys for
 * identity endpoints, and publishes the public JWKS.
 */
@Component
public class RsaAccessTokens implements TokenIssuer, TokenVerifier {

	private static final String TOKEN_TYPE_CLAIM = "tokenType";
	private static final String ACCESS_TOKEN_TYPE = "ACCESS";
	private static final String SESSION_ID_CLAIM = "sid";

	private final RSAKey activeKey;
	private final JWKSet publicKeySet;
	private final RSASSASigner signer;
	private final Map<String, RSASSAVerifier> verifiers;
	private final Duration ttl;
	private final String issuer;

	@Autowired
	RsaAccessTokens(
			@Value("${identity.access-token-ttl}") Duration ttl,
			@Value("${identity.issuer}") String issuer,
			@Value("${identity.signing.jwks:}") String jwksJson,
			@Value("${identity.signing.key-file:}") String keyFile,
			@Value("${identity.signing.active-key-id:}") String activeKeyId,
			@Value("${identity.signing.previous-public-jwks:}") String previousPublicJwksJson)
			throws JOSEException, IOException {
		this(SigningKeys.load(jwksJson, keyFile, activeKeyId, previousPublicJwksJson), ttl, issuer);
	}

	RsaAccessTokens(Duration ttl, String issuer) throws JOSEException {
		this(SigningKeys.ephemeral(), ttl, issuer);
	}

	RsaAccessTokens(RSAKey key, Duration ttl, String issuer) throws JOSEException {
		this(SigningKeys.fromKeys(key, List.of()), ttl, issuer);
	}

	RsaAccessTokens(SigningKeys keys, Duration ttl, String issuer) throws JOSEException {
		this.activeKey = keys.activeKey();
		this.publicKeySet = keys.publicKeySet();
		this.signer = new RSASSASigner(activeKey);
		this.verifiers = keys.verifiers();
		this.ttl = ttl;
		this.issuer = issuer;
	}

	@Override
	public String accessToken(Customer customer, UUID familyId) {
		Instant now = Instant.now();
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(activeKey.getKeyID()).build(),
				new JWTClaimsSet.Builder()
					.issuer(issuer)
					.subject(Long.toString(customer.id()))
					.claim("role", customer.role())
					.claim(TOKEN_TYPE_CLAIM, ACCESS_TOKEN_TYPE)
					.claim(SESSION_ID_CLAIM, familyId.toString())
					.issueTime(Date.from(now))
					.expirationTime(Date.from(now.plus(ttl)))
					.build());
		try {
			jwt.sign(signer);
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
		return jwt.serialize();
	}

	@Override
	public Optional<AuthenticatedSession> verify(String accessToken) {
		return parseVerified(accessToken, true);
	}

	@Override
	public Optional<AuthenticatedSession> verifyIgnoringExpiry(String accessToken) {
		return parseVerified(accessToken, false);
	}

	private Optional<AuthenticatedSession> parseVerified(String accessToken, boolean checkExpiry) {
		try {
			SignedJWT jwt = SignedJWT.parse(accessToken);
			String keyId = jwt.getHeader().getKeyID();
			RSASSAVerifier verifier = keyId == null ? null : verifiers.get(keyId);
			if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())
					|| verifier == null
					|| !jwt.verify(verifier)) {
				return Optional.empty();
			}
			JWTClaimsSet claims = jwt.getJWTClaimsSet();
			Instant now = Instant.now();
			Date exp = claims.getExpirationTime();
			Date nbf = claims.getNotBeforeTime();
			if (!issuer.equals(claims.getIssuer())
					|| !ACCESS_TOKEN_TYPE.equals(claims.getStringClaim(TOKEN_TYPE_CLAIM))
					|| exp == null
					|| (checkExpiry && (!exp.toInstant().isAfter(now)
							|| (nbf != null && nbf.toInstant().isAfter(now))))) {
				return Optional.empty();
			}
			String sub = claims.getSubject();
			String sid = claims.getStringClaim(SESSION_ID_CLAIM);
			if (sub == null || sid == null) {
				return Optional.empty();
			}
			return Optional.of(new AuthenticatedSession(Long.parseLong(sub), UUID.fromString(sid)));
		}
		catch (ParseException | JOSEException | IllegalArgumentException e) {
			return Optional.empty();
		}
	}

	/** Public keys only: the active signing key first, followed by any previous verification keys. */
	public JWKSet publicKeys() {
		return publicKeySet;
	}
}
