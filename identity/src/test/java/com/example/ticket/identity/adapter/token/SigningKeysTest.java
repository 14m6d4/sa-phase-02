package com.example.ticket.identity.adapter.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.example.ticket.identity.domain.Customer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;

/** Unit tests for {@link SigningKeys} configuration, file sharing, concurrent cold start and rotation validation. */
class SigningKeysTest {

	private static final String ISSUER = "http://identity:8080";
	private static final Customer CUSTOMER = new Customer(7L, "bob@example.com", "hash", "Bob", "CUSTOMER");

	@TempDir
	Path tempDir;

	@Test
	void loadsSharedKeyFromInlineJwksAndSelectsConfiguredActiveKeyId() throws Exception {
		RSAKey key1 = new RSAKeyGenerator(2048).keyID("k1").generate();
		RSAKey key2 = new RSAKeyGenerator(2048).keyID("k2").generate();
		String jwksJson = new JWKSet(List.of(key1, key2)).toString(false);

		SigningKeys loadedA = SigningKeys.load(SigningKeys.Config.inline(jwksJson, "k2"));
		SigningKeys loadedB = SigningKeys.load(SigningKeys.Config.inline(jwksJson, "k2"));

		assertThat(loadedA.activeKey().getKeyID()).isEqualTo("k2");
		assertThat(loadedB.activeKey().getKeyID()).isEqualTo("k2");
		assertThat(loadedA.publicKeySet().getKeys()).extracting(JWK::getKeyID).containsExactly("k2", "k1");
		assertThat(loadedA.publicKeySet().getKeys()).allSatisfy(k -> assertThat(k.isPrivate()).isFalse());

		var tokensA = new RsaAccessTokens(loadedA, Duration.ofMinutes(5), ISSUER);
		var tokensB = new RsaAccessTokens(loadedB, Duration.ofMinutes(5), ISSUER);
		String token = tokensA.accessToken(CUSTOMER, UUID.randomUUID());
		assertThat(tokensB.verify(token)).isPresent();
	}

	@Test
	void createsKeyFileOnceAndPersistsAcrossRestartsAndReadOnlyMounts() throws Exception {
		// owner-only and read-only permissions need a POSIX file system (the container's)
		assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		Path keyFile = tempDir.resolve("nested/jwks.json");

		SigningKeys first = SigningKeys.load(SigningKeys.Config.file(keyFile));
		assertThat(keyFile).exists();
		assertThat(Files.getPosixFilePermissions(keyFile))
			.containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

		SigningKeys restarted = SigningKeys.load(SigningKeys.Config.file(keyFile));
		assertThat(restarted.activeKey().getKeyID()).isEqualTo(first.activeKey().getKeyID());
		assertThat(restarted.activeKey().getModulus()).isEqualTo(first.activeKey().getModulus());

		// Pre-existing key file inside a read-only directory loads without needing write access
		Path roDir = tempDir.resolve("ro-secret");
		Files.createDirectories(roDir);
		Path roFile = roDir.resolve("jwks.json");
		RSAKey secretKey = SigningKeys.generateRsaKey();
		Files.writeString(roFile, new JWKSet(secretKey).toString(false), StandardCharsets.UTF_8);
		Files.setPosixFilePermissions(roDir, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
		try {
			SigningKeys fromRo = SigningKeys.load(SigningKeys.Config.file(roFile));
			assertThat(fromRo.activeKey().getKeyID()).isEqualTo(secretKey.getKeyID());

			// Missing key file inside a read-only mount fails clearly without trying to create a .lock file
			Path missingInRo = roDir.resolve("missing.json");
			assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.file(missingInRo)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("not writable");
		}
		finally {
			Files.setPosixFilePermissions(roDir,
					Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
							PosixFilePermission.OWNER_EXECUTE));
		}
	}

	@Test
	void inlineJwksTakesPrecedenceOverKeyFileWithoutCreatingFile() throws Exception {
		RSAKey inlineKey = new RSAKeyGenerator(2048).keyID("inline-1").generate();
		Path unusedFile = tempDir.resolve("unused/jwks.json");

		SigningKeys loaded = SigningKeys.load(
				new SigningKeys.Config(new JWKSet(inlineKey).toString(false), unusedFile.toString(), ""));

		assertThat(loaded.activeKey().getKeyID()).isEqualTo("inline-1");
		assertThat(unusedFile).doesNotExist();
	}

	@Test
	void concurrentColdStartOnSharedKeyFileProducesOneSharedKeyAcrossAllInstances() throws Exception {
		Path sharedFile = tempDir.resolve("concurrent/jwks.json");
		int workers = 8;
		CountDownLatch ready = new CountDownLatch(workers);
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		try {
			List<Future<SigningKeys>> futures = new ArrayList<>();
			for (int i = 0; i < workers; i++) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					start.await();
					return SigningKeys.load(SigningKeys.Config.file(sharedFile));
				}));
			}
			ready.await();
			start.countDown();

			List<SigningKeys> results = new ArrayList<>();
			for (Future<SigningKeys> future : futures) {
				results.add(future.get());
			}

			String expectedKid = results.getFirst().activeKey().getKeyID();
			String expectedModulus = results.getFirst().activeKey().getModulus().toString();
			assertThat(results).allSatisfy(keys -> {
				assertThat(keys.activeKey().getKeyID()).isEqualTo(expectedKid);
				assertThat(keys.activeKey().getModulus().toString()).isEqualTo(expectedModulus);
			});

			// A token minted by instance 0 verifies on every other instance
			var issuerInstance = new RsaAccessTokens(results.getFirst(), Duration.ofMinutes(5), ISSUER);
			String jwt = issuerInstance.accessToken(CUSTOMER, UUID.randomUUID());
			for (SigningKeys result : results) {
				var verifierInstance = new RsaAccessTokens(result, Duration.ofMinutes(5), ISSUER);
				assertThat(verifierInstance.verify(jwt)).isPresent();
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void rotatedKeySetWithOnePrivateAndOnePreviousPublicKeyNeedsNoActiveKeyId() throws Exception {
		RSAKey active = new RSAKeyGenerator(2048).keyID("active-1").generate();
		RSAKey previous = new RSAKeyGenerator(2048).keyID("prev-1").generate();

		String rotatedJson = new JWKSet(List.of(active, previous.toPublicJWK())).toString(false);
		SigningKeys loaded = SigningKeys.load(SigningKeys.Config.inline(rotatedJson, ""));

		assertThat(loaded.activeKey().getKeyID()).isEqualTo("active-1");
		assertThat(loaded.publicKeySet().getKeys()).extracting(JWK::getKeyID).containsExactly("active-1", "prev-1");
		assertThat(loaded.publicKeySet().getKeys()).allSatisfy(k -> assertThat(k.isPrivate()).isFalse());
		assertThat(loaded.verifiers()).containsOnlyKeys("active-1", "prev-1");
	}

	@Test
	void rejectsInvalidSigningKeyConfiguration() throws Exception {
		RSAKey publicOnly = new RSAKeyGenerator(2048).keyID("pub-1").generate().toPublicJWK();
		RSAKey missingKid = new RSAKeyGenerator(2048).generate();
		RSAKey encKey = new RSAKeyGenerator(2048).keyID("enc-1").keyUse(KeyUse.ENCRYPTION).generate();
		RSAKey wrongAlg = new RSAKeyGenerator(2048).keyID("rs512").algorithm(JWSAlgorithm.RS512).generate();
		OctetSequenceKey symmetric = new OctetSequenceKeyGenerator(256).keyID("sym-1").generate();
		RSAKey k1 = new RSAKeyGenerator(2048).keyID("dup").generate();
		RSAKey k1Conflict = new RSAKeyGenerator(2048).keyID("dup").generate();
		RSAKey k2 = new RSAKeyGenerator(2048).keyID("k2").generate();

		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline("{not json", "")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(publicOnly).toString(), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("private RSA key");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(missingKid).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("kid");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(encKey).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("key use");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(wrongAlg).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("algorithm");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(symmetric).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Only RSA keys");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.inline(new JWKSet(k1).toString(false), "missing")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Active signing key id not found");
		assertThatThrownBy(() -> SigningKeys.load(
				SigningKeys.Config.inline(new JWKSet(List.of(k1, publicOnly)).toString(false), "pub-1")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("private key material");
		assertThatThrownBy(() -> SigningKeys.load(
				SigningKeys.Config.inline(new JWKSet(List.of(k1, k1Conflict)).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Duplicate key id");
		assertThatThrownBy(() -> SigningKeys.load(
				SigningKeys.Config.inline(new JWKSet(List.of(k1, k2)).toString(false), "")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("multiple private RSA keys");
		assertThatThrownBy(() -> SigningKeys.load(new SigningKeys.Config("", "", "orphan-kid")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("active-key-id");
		assertThatThrownBy(() -> SigningKeys.load(SigningKeys.Config.file(tempDir)))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("directory");
	}
}
