package com.example.ticket.identity.adapter.token;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.TokenIssuer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** Signs access tokens with RS256 and publishes the public key as a JWKS. */
@Component
public class RsaAccessTokens implements TokenIssuer {

	// ponytail: a key per process, so a restart logs everyone out (5 min tokens) and identity
	// runs as one instance; "identity scale-out" (#51) loads a shared key from a secret.
	private final RSAKey key;
	private final RSASSASigner signer;
	private final Duration ttl;
	private final String issuer;

	RsaAccessTokens(@Value("${identity.access-token-ttl}") Duration ttl, @Value("${identity.issuer}") String issuer)
			throws JOSEException {
		this.key = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
		this.signer = new RSASSASigner(key);
		this.ttl = ttl;
		this.issuer = issuer;
	}

	@Override
	public String accessToken(Customer customer) {
		Instant now = Instant.now();
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
				new JWTClaimsSet.Builder().issuer(issuer).subject(Long.toString(customer.id())).claim("role", customer.role())
					.issueTime(Date.from(now)).expirationTime(Date.from(now.plus(ttl))).build());
		try {
			jwt.sign(signer);
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
		return jwt.serialize();
	}

	/** Public keys only. */
	public JWKSet publicKeys() {
		return new JWKSet(key.toPublicJWK());
	}
}
