package com.example.ticket.waitingroom.adapter.token;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import com.example.ticket.waitingroom.domain.AdmissionTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Signs admission tokens with RS256 (#18): subject the Customer id, claim {@code eventId}, {@code tokenType: ADMISSION},
 * expiring with the Admission. sales verifies them against {@link #publicKeys()}, served as this service's JWKS, so it
 * can check them but never mint one.
 *
 * <p>Scaled instances must sign with one key, since sales may fetch the JWKS from any of them. With a key file, the
 * first instance to start generates the key and publishes the file with an atomic hard link; every other instance,
 * and every restart, reads that file. Without one, the key is ephemeral (tests).
 */
public class RsaAdmissionTokens implements AdmissionTokens {

	static final String TOKEN_TYPE = "ADMISSION";

	private final RSAKey key;
	private final RSASSASigner signer;
	private final String issuer;
	private final Clock clock;

	public RsaAdmissionTokens(RSAKey key, String issuer, Clock clock) {
		this.key = key;
		this.issuer = issuer;
		this.clock = clock;
		try {
			this.signer = new RSASSASigner(key);
		}
		catch (JOSEException e) {
			throw new IllegalArgumentException("not an RSA private key", e);
		}
	}

	@Override
	public String sign(long customerId, long eventId, Instant expiresAt) {
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
				new JWTClaimsSet.Builder()
					.issuer(issuer)
					.subject(Long.toString(customerId))
					.claim("eventId", eventId)
					.claim("tokenType", TOKEN_TYPE)
					.issueTime(Date.from(clock.instant()))
					.expirationTime(Date.from(expiresAt))
					.build());
		try {
			jwt.sign(signer);
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
		return jwt.serialize();
	}

	/** The public key only. */
	public JWKSet publicKeys() {
		return new JWKSet(key.toPublicJWK());
	}

	/** The key in {@code keyFile}, created there by whichever instance comes first; ephemeral when blank. */
	public static RSAKey signingKey(String keyFile) {
		if (keyFile == null || keyFile.isBlank()) {
			return generate();
		}
		Path path = Path.of(keyFile);
		try {
			if (!Files.exists(path)) {
				publish(path, generate());
			}
			return (RSAKey) JWKSet.parse(Files.readString(path, StandardCharsets.UTF_8)).getKeys().getFirst();
		}
		catch (IOException e) {
			throw new UncheckedIOException("cannot read or create the signing key file " + path, e);
		}
		catch (ParseException | ClassCastException e) {
			throw new IllegalStateException("the signing key file " + path + " holds no RSA JWK", e);
		}
	}

	/** Writes a private temporary file, then links it into place: a concurrent loser keeps the winner's key. */
	private static void publish(Path path, RSAKey key) throws IOException {
		Path dir = path.toAbsolutePath().getParent();
		Files.createDirectories(dir);
		Path tmp = Files.createTempFile(dir, ".jwks-", ".tmp",
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		try {
			Files.writeString(tmp, new JWKSet(key).toString(false), StandardCharsets.UTF_8);
			Files.createLink(path, tmp);
		}
		catch (FileAlreadyExistsException e) {
			// another instance won the race; read its key
		}
		finally {
			Files.deleteIfExists(tmp);
		}
	}

	private static RSAKey generate() {
		try {
			return new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
				.keyID(UUID.randomUUID().toString()).generate();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}
}
