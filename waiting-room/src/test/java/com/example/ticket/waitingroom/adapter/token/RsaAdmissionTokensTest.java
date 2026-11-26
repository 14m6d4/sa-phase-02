package com.example.ticket.waitingroom.adapter.token;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;

class RsaAdmissionTokensTest {

	@TempDir
	Path dir;

	@Test
	void instancesStartingTogetherShareOneKeyFile() throws Exception {
		Path file = dir.resolve("keys/jwks.json");
		var starts = new ArrayList<CompletableFuture<RSAKey>>();
		for (int i = 0; i < 8; i++) {
			starts.add(CompletableFuture.supplyAsync(() -> RsaAdmissionTokens.signingKey(file.toString())));
		}
		String kid = starts.getFirst().get().getKeyID();
		for (var start : starts) {
			assertThat(start.get().getKeyID()).isEqualTo(kid);
		}
		assertThat(RsaAdmissionTokens.signingKey(file.toString()).getKeyID()).isEqualTo(kid); // a restart
		assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
		try (var left = Files.list(file.getParent())) {
			assertThat(left).containsExactly(file); // no temporary file left behind
		}
	}

	@Test
	void withoutAKeyFileEveryInstanceHasItsOwnKey() {
		assertThat(RsaAdmissionTokens.signingKey("").getKeyID()).isNotEqualTo(RsaAdmissionTokens.signingKey("").getKeyID());
	}

	@Test
	void tokenIsBoundToTheCustomerAndTheEventAndVerifiesWithThePublicKeyOnly() throws Exception {
		var tokens = new RsaAdmissionTokens(RsaAdmissionTokens.signingKey(""), "http://waiting-room:8080",
				Clock.systemUTC());
		Instant until = Instant.now().plusSeconds(120);
		SignedJWT jwt = SignedJWT.parse(tokens.sign(7, 42, until));
		RSAKey published = (RSAKey) tokens.publicKeys().getKeys().getFirst();
		assertThat(published.isPrivate()).isFalse();
		assertThat(jwt.verify(new RSASSAVerifier(published))).isTrue();
		var claims = jwt.getJWTClaimsSet();
		assertThat(claims.getSubject()).isEqualTo("7");
		assertThat(claims.getLongClaim("eventId")).isEqualTo(42);
		assertThat(claims.getStringClaim("tokenType")).isEqualTo("ADMISSION");
		assertThat(claims.getExpirationTime().toInstant().getEpochSecond()).isEqualTo(until.getEpochSecond());
	}
}
