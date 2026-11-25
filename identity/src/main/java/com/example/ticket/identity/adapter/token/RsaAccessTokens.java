package com.example.ticket.identity.adapter.token;

import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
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
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** Signs access tokens with RS256, verifies them locally for identity endpoints and publishes the public JWKS. */
@Component
public class RsaAccessTokens implements TokenIssuer, TokenVerifier {

	private static final String TOKEN_TYPE_CLAIM = "tokenType";
	private static final String ACCESS_TOKEN_TYPE = "ACCESS";
	private static final String SESSION_ID_CLAIM = "sid";

	// ponytail: a key per process, so a restart logs everyone out (5 min tokens) and identity
	// runs as one instance; "identity scale-out" (#51) loads a shared key from a secret.
	private final RSAKey key;
	private final RSASSASigner signer;
	private final RSASSAVerifier verifier;
	private final Duration ttl;
	private final String issuer;

	@Autowired
	RsaAccessTokens(@Value("${identity.access-token-ttl}") Duration ttl, @Value("${identity.issuer}") String issuer)
			throws JOSEException {
		this(new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate(), ttl, issuer);
	}

	RsaAccessTokens(RSAKey key, Duration ttl, String issuer) throws JOSEException {
		this.key = key;
		this.signer = new RSASSASigner(key);
		this.verifier = new RSASSAVerifier(key.toRSAPublicKey());
		this.ttl = ttl;
		this.issuer = issuer;
	}

	@Override
	public String accessToken(Customer customer, UUID familyId) {
		Instant now = Instant.now();
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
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
			if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())
					|| !key.getKeyID().equals(jwt.getHeader().getKeyID())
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

	/** Public keys only. */
	public JWKSet publicKeys() {
		return new JWKSet(key.toPublicJWK());
	}
}
