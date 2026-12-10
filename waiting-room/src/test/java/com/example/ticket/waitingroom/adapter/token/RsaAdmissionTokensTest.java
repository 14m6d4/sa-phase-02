package com.example.ticket.waitingroom.adapter.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.example.ticket.security.AdmissionToken;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;

class RsaAdmissionTokensTest {

	@TempDir
	Path dir;

	@Test
	void instancesStartingTogetherShareOneKeyFile() throws Exception {
		// the key file is created owner-only, which needs a POSIX file system (the container's)
		assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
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
	void tokenAdmitsItsCustomerToItsEventUnderThePublicKey() {
		RSAKey key = RsaAdmissionTokens.signingKey("");
		var tokens = new RsaAdmissionTokens(key, "http://waiting-room:8080", Clock.systemUTC());
		var verifier = AdmissionToken.verifier(new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())),
				"http://waiting-room:8080");
		String token = tokens.sign(7, 42, Instant.now().plusSeconds(120));
		assertThat(verifier.admits(token, 7, 42)).isTrue();
		assertThat(verifier.admits(token, 7, 43)).isFalse();
	}
}
