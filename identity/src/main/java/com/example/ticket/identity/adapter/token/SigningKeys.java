package com.example.ticket.identity.adapter.token;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;

/**
 * Loads, validates and coordinates the RS256 signing key ring used by {@link RsaAccessTokens}.
 *
 * <p>Supports three modes:
 * <ol>
 *   <li>Explicit inline JWK Set JSON ({@code identity.signing.jwks}, highest precedence), holding the active private
 *       RSA key and any previous public or private keys for zero-downtime key rotation.</li>
 *   <li>Shared JWK Set file ({@code identity.signing.key-file}), read directly when present (compatible with read-only
 *       secret mounts) or initialized once with cross-process locking and atomic hard-link publication on a fresh
 *       shared volume so scaled instances booting concurrently share the exact same key.</li>
 *   <li>Ephemeral 2048-bit RSA key when neither is configured (for local tests).</li>
 * </ol>
 */
final class SigningKeys {

	private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);
	private static final int MIN_RSA_KEY_BITS = 2048;
	private static final ConcurrentHashMap<Path, ReentrantLock> FILE_LOCKS = new ConcurrentHashMap<>();

	private final RSAKey activeKey;
	private final JWKSet publicKeySet;
	private final Map<String, RSASSAVerifier> verifiers;

	record Config(String jwks, String keyFile, String activeKeyId) {

		static Config inline(String jwks, String activeKeyId) {
			return new Config(jwks, "", activeKeyId);
		}

		static Config file(Path keyFile) {
			return new Config("", keyFile.toString(), "");
		}
	}

	private SigningKeys(RSAKey activeKey, JWKSet publicKeySet, Map<String, RSASSAVerifier> verifiers) {
		this.activeKey = activeKey;
		this.publicKeySet = publicKeySet;
		this.verifiers = verifiers;
	}

	static SigningKeys ephemeral() throws JOSEException {
		return fromKeys(generateRsaKey(), List.of());
	}

	static SigningKeys fromKeys(RSAKey activeKey, List<RSAKey> previousKeys) throws JOSEException {
		List<JWK> keys = new ArrayList<>();
		keys.add(activeKey);
		keys.addAll(previousKeys);
		return build(new JWKSet(keys), activeKey.getKeyID());
	}

	static SigningKeys load(Config config) throws JOSEException, IOException {
		boolean hasJwks = isPresent(config.jwks());
		boolean hasKeyFile = isPresent(config.keyFile());
		boolean hasActiveKeyId = isPresent(config.activeKeyId());

		JWKSet keySet;
		String sourceDescription;
		if (hasJwks) {
			keySet = parseJwkSet(config.jwks(), "identity.signing.jwks");
			sourceDescription = "inline JWK Set";
		}
		else if (hasKeyFile) {
			Path path = Path.of(config.keyFile().trim());
			keySet = loadOrCreateKeyFile(path);
			sourceDescription = "key file " + path.toAbsolutePath().normalize();
		}
		else {
			if (hasActiveKeyId) {
				throw new IllegalArgumentException(
						"identity.signing.active-key-id requires identity.signing.jwks or identity.signing.key-file");
			}
			keySet = new JWKSet(generateRsaKey());
			sourceDescription = "ephemeral key";
		}

		SigningKeys loaded = build(keySet, hasActiveKeyId ? config.activeKeyId().trim() : null);
		log.info("Loaded signing key ring from {} (active kid={}, published keys={})",
				sourceDescription, loaded.activeKey.getKeyID(), loaded.publicKeySet.getKeys().size());
		return loaded;
	}

	RSAKey activeKey() {
		return activeKey;
	}

	JWKSet publicKeySet() {
		return publicKeySet;
	}

	Map<String, RSASSAVerifier> verifiers() {
		return verifiers;
	}

	static RSAKey generateRsaKey() throws JOSEException {
		return new RSAKeyGenerator(MIN_RSA_KEY_BITS)
			.keyUse(KeyUse.SIGNATURE)
			.algorithm(JWSAlgorithm.RS256)
			.keyID(UUID.randomUUID().toString())
			.generate();
	}

	private static SigningKeys build(JWKSet jwkSet, String activeKeyId) throws JOSEException {
		Map<String, RSAKey> keysByKid = extractValidatedRsaKeys(jwkSet, "signing JWK set");
		if (keysByKid.isEmpty()) {
			throw new IllegalArgumentException("Signing JWK set must contain at least one private RSA key");
		}

		RSAKey active = selectActiveKey(keysByKid, activeKeyId);

		// Publish active key first in the JWKS, followed by any previous verification keys (public material only).
		Map<String, RSASSAVerifier> verifierMap = new LinkedHashMap<>();
		List<JWK> published = new ArrayList<>(keysByKid.size());
		addPublicVerifier(active.toPublicJWK(), published, verifierMap);
		for (RSAKey candidate : keysByKid.values()) {
			if (candidate != active) {
				addPublicVerifier(candidate.toPublicJWK(), published, verifierMap);
			}
		}

		return new SigningKeys(active, new JWKSet(published), Map.copyOf(verifierMap));
	}

	private static void addPublicVerifier(RSAKey publicKey, List<JWK> published,
			Map<String, RSASSAVerifier> verifierMap) throws JOSEException {
		published.add(publicKey);
		verifierMap.put(publicKey.getKeyID(), new RSASSAVerifier(publicKey.toRSAPublicKey()));
	}

	private static RSAKey selectActiveKey(Map<String, RSAKey> keysByKid, String activeKeyId) {
		if (activeKeyId != null) {
			RSAKey matched = keysByKid.get(activeKeyId);
			if (matched == null) {
				throw new IllegalArgumentException("Active signing key id not found in JWK set: " + activeKeyId);
			}
			if (!matched.isPrivate()) {
				throw new IllegalArgumentException(
						"Active signing key must include private key material: " + activeKeyId);
			}
			return matched;
		}
		List<RSAKey> privateKeys = keysByKid.values().stream().filter(RSAKey::isPrivate).toList();
		if (privateKeys.isEmpty()) {
			throw new IllegalArgumentException("Signing JWK set must contain at least one private RSA key");
		}
		if (privateKeys.size() > 1) {
			throw new IllegalArgumentException(
					"Signing JWK set contains multiple private RSA keys; set identity.signing.active-key-id");
		}
		return privateKeys.getFirst();
	}

	private static Map<String, RSAKey> extractValidatedRsaKeys(JWKSet jwkSet, String source) {
		Map<String, RSAKey> keysByKid = new LinkedHashMap<>();
		for (JWK jwk : jwkSet.getKeys()) {
			if (!(jwk instanceof RSAKey rsaKey)) {
				throw new IllegalArgumentException("Only RSA keys are supported in " + source + ", got: "
						+ jwk.getKeyType());
			}
			String kid = rsaKey.getKeyID();
			if (kid == null || kid.isBlank()) {
				throw new IllegalArgumentException("Every RSA key in " + source + " must have a non-blank kid");
			}
			if (rsaKey.getKeyUse() != null && !KeyUse.SIGNATURE.equals(rsaKey.getKeyUse())) {
				throw new IllegalArgumentException("Unsupported key use in " + source + " for kid " + kid + ": "
						+ rsaKey.getKeyUse());
			}
			if (rsaKey.getAlgorithm() != null && !JWSAlgorithm.RS256.equals(rsaKey.getAlgorithm())) {
				throw new IllegalArgumentException("Unsupported algorithm in " + source + " for kid " + kid + ": "
						+ rsaKey.getAlgorithm());
			}
			if (rsaKey.size() < MIN_RSA_KEY_BITS) {
				throw new IllegalArgumentException("RSA key in " + source + " for kid " + kid + " must be at least "
						+ MIN_RSA_KEY_BITS + " bits, got " + rsaKey.size());
			}
			if (keysByKid.putIfAbsent(kid, rsaKey) != null) {
				throw new IllegalArgumentException("Duplicate key id in " + source + ": " + kid);
			}
		}
		return keysByKid;
	}

	private static JWKSet loadOrCreateKeyFile(Path path) throws IOException, JOSEException {
		Path normalized = path.toAbsolutePath().normalize();
		if (Files.isDirectory(normalized)) {
			throw new IllegalArgumentException("Signing key file path is a directory: " + normalized);
		}
		// Fast path: read directly when present so read-only secret mounts need no write access.
		if (Files.exists(normalized)) {
			return parseJwkSet(Files.readString(normalized, StandardCharsets.UTF_8), "signing key file " + normalized);
		}

		Path parent = normalized.getParent();
		if (parent != null) {
			if (Files.exists(parent) && !Files.isWritable(parent)) {
				throw new IllegalStateException(
						"Signing key file does not exist and parent directory is not writable: " + normalized);
			}
			Files.createDirectories(parent);
		}

		ReentrantLock jvmLock = FILE_LOCKS.computeIfAbsent(normalized, ignored -> new ReentrantLock());
		jvmLock.lock();
		try {
			Path lockPath = normalized.resolveSibling(normalized.getFileName() + ".lock");
			try (FileChannel lockChannel = FileChannel.open(lockPath,
					StandardOpenOption.CREATE, StandardOpenOption.WRITE);
					FileLock ignored = lockChannel.lock()) {
				if (Files.exists(normalized)) {
					return parseJwkSet(Files.readString(normalized, StandardCharsets.UTF_8),
							"signing key file " + normalized);
				}
				RSAKey generated = generateRsaKey();
				byte[] jsonBytes = new JWKSet(generated).toString(false).getBytes(StandardCharsets.UTF_8);
				writeAtomicallyWithoutOverwrite(normalized, jsonBytes);
				return parseJwkSet(Files.readString(normalized, StandardCharsets.UTF_8),
						"signing key file " + normalized);
			}
		}
		finally {
			jvmLock.unlock();
		}
	}

	private static void writeAtomicallyWithoutOverwrite(Path target, byte[] content) throws IOException {
		Path parent = target.getParent();
		Path temp = Files.createTempFile(parent, target.getFileName().toString() + ".", ".tmp");
		try {
			restrictPermissions(temp);
			try (FileChannel out = FileChannel.open(temp,
					StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				ByteBuffer buffer = ByteBuffer.wrap(content);
				while (buffer.hasRemaining()) {
					out.write(buffer);
				}
				out.force(true);
			}
			try {
				// Hard link publishes the complete file atomically and never overwrites an existing target.
				Files.createLink(target, temp);
			}
			catch (FileAlreadyExistsException ignored) {
				// Another instance won the race; caller re-reads target.
			}
			catch (UnsupportedOperationException e) {
				// Only used on filesystems without hard links, while holding the exclusive FileLock.
				if (!Files.exists(target)) {
					Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
				}
			}
		}
		finally {
			Files.deleteIfExists(temp);
		}
	}

	private static void restrictPermissions(Path path) throws IOException {
		try {
			Files.setPosixFilePermissions(path,
					EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
		}
		catch (UnsupportedOperationException ignored) {
			// Non-POSIX filesystem.
		}
	}

	private static JWKSet parseJwkSet(String json, String source) {
		try {
			return JWKSet.parse(json);
		}
		catch (ParseException e) {
			throw new IllegalArgumentException("Invalid JWK set in " + source, e);
		}
	}

	private static boolean isPresent(String value) {
		return value != null && !value.isBlank();
	}
}
