package com.example.ticket.identity.adapter.token;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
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
 *   <li>Explicit inline JWK Set JSON ({@code identity.signing.jwks}, highest precedence), which may hold the active
 *       private RSA key plus previous public or private keys for zero-downtime rotation.</li>
 *   <li>Shared JWK Set file ({@code identity.signing.key-file}), read directly when present (compatible with read-only
 *       secret mounts) or initialized once with cross-process locking and atomic link/move on a fresh shared volume so
 *       scaled instances booting concurrently share the exact same key.</li>
 *   <li>Ephemeral 2048-bit RSA key when neither is configured (for local tests).</li>
 * </ol>
 *
 * <p>Additional previous public keys may also be supplied via {@code identity.signing.previous-public-jwks}.
 */
final class SigningKeys {

	private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);
	private static final int MIN_RSA_KEY_BITS = 2048;
	private static final ConcurrentHashMap<Path, ReentrantLock> FILE_LOCKS = new ConcurrentHashMap<>();

	private final RSAKey activeKey;
	private final JWKSet publicKeySet;
	private final Map<String, RSASSAVerifier> verifiers;

	private SigningKeys(RSAKey activeKey, JWKSet publicKeySet, Map<String, RSASSAVerifier> verifiers) {
		this.activeKey = activeKey;
		this.publicKeySet = publicKeySet;
		this.verifiers = verifiers;
	}

	static SigningKeys ephemeral() throws JOSEException {
		return fromKeys(generateRsaKey(), List.of());
	}

	static SigningKeys fromKeys(RSAKey activeKey, List<RSAKey> previousKeys) throws JOSEException {
		List<JWK> primary = new ArrayList<>();
		primary.add(activeKey);
		primary.addAll(previousKeys);
		return build(new JWKSet(primary), activeKey.getKeyID(), null);
	}

	static SigningKeys load(String jwksJson, String keyFile, String activeKeyId, String previousPublicJwksJson)
			throws JOSEException, IOException {
		boolean hasJwks = isPresent(jwksJson);
		boolean hasKeyFile = isPresent(keyFile);
		boolean hasActiveKeyId = isPresent(activeKeyId);
		JWKSet previousSet = isPresent(previousPublicJwksJson)
				? parseJwkSet(previousPublicJwksJson, "identity.signing.previous-public-jwks")
				: null;

		JWKSet primarySet;
		String sourceDescription;
		if (hasJwks) {
			primarySet = parseJwkSet(jwksJson, "identity.signing.jwks");
			sourceDescription = "inline JWK Set";
		}
		else if (hasKeyFile) {
			Path path = Path.of(keyFile.trim());
			primarySet = loadOrCreateKeyFile(path);
			sourceDescription = "key file " + path.toAbsolutePath().normalize();
		}
		else {
			if (hasActiveKeyId) {
				throw new IllegalArgumentException(
						"identity.signing.active-key-id requires identity.signing.jwks or identity.signing.key-file");
			}
			primarySet = new JWKSet(generateRsaKey());
			sourceDescription = "ephemeral key";
		}

		SigningKeys loaded = build(primarySet, hasActiveKeyId ? activeKeyId.trim() : null, previousSet);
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

	private static SigningKeys build(JWKSet primarySet, String activeKeyId, JWKSet previousSet) throws JOSEException {
		List<RSAKey> primaryKeys = extractValidatedRsaKeys(primarySet, "signing JWK set");
		if (primaryKeys.isEmpty()) {
			throw new IllegalArgumentException("Signing JWK set must contain at least one private RSA key");
		}

		RSAKey active = selectActiveKey(primaryKeys, activeKeyId);

		// Preserve active key first in the published JWKS, then remaining primary keys, then previous-public-jwks.
		Map<String, RSAKey> publicByKid = new LinkedHashMap<>();
		publicByKid.put(active.getKeyID(), active.toPublicJWK());

		for (RSAKey candidate : primaryKeys) {
			if (candidate == active) {
				continue;
			}
			String kid = candidate.getKeyID();
			if (publicByKid.containsKey(kid)) {
				throw new IllegalArgumentException("Duplicate key id in signing JWK set: " + kid);
			}
			publicByKid.put(kid, candidate.toPublicJWK());
		}

		if (previousSet != null) {
			for (RSAKey candidate : extractValidatedRsaKeys(previousSet, "identity.signing.previous-public-jwks")) {
				RSAKey publicCandidate = candidate.toPublicJWK();
				String kid = publicCandidate.getKeyID();
				RSAKey existing = publicByKid.get(kid);
				if (existing != null) {
					if (!samePublicMaterial(existing, publicCandidate)) {
						throw new IllegalArgumentException("Conflicting key material for duplicate key id: " + kid);
					}
					continue;
				}
				publicByKid.put(kid, publicCandidate);
			}
		}

		Map<String, RSASSAVerifier> verifierMap = new LinkedHashMap<>();
		List<JWK> published = new ArrayList<>(publicByKid.size());
		for (Map.Entry<String, RSAKey> entry : publicByKid.entrySet()) {
			RSAKey publicKey = entry.getValue();
			published.add(publicKey);
			verifierMap.put(entry.getKey(), new RSASSAVerifier(publicKey.toRSAPublicKey()));
		}

		return new SigningKeys(active, new JWKSet(published), Map.copyOf(verifierMap));
	}

	private static RSAKey selectActiveKey(List<RSAKey> keys, String activeKeyId) {
		if (activeKeyId != null) {
			RSAKey matched = null;
			for (RSAKey key : keys) {
				if (activeKeyId.equals(key.getKeyID())) {
					if (matched != null) {
						throw new IllegalArgumentException("Duplicate key id in signing JWK set: " + activeKeyId);
					}
					matched = key;
				}
			}
			if (matched == null) {
				throw new IllegalArgumentException("Active signing key id not found in JWK set: " + activeKeyId);
			}
			if (!matched.isPrivate()) {
				throw new IllegalArgumentException(
						"Active signing key must include private key material: " + activeKeyId);
			}
			return matched;
		}
		for (RSAKey key : keys) {
			if (key.isPrivate()) {
				return key;
			}
		}
		throw new IllegalArgumentException("Signing JWK set must contain at least one private RSA key");
	}

	private static List<RSAKey> extractValidatedRsaKeys(JWKSet jwkSet, String source) {
		List<RSAKey> result = new ArrayList<>();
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
			result.add(rsaKey);
		}
		return result;
	}

	private static boolean samePublicMaterial(RSAKey a, RSAKey b) {
		return a.getModulus().equals(b.getModulus()) && a.getPublicExponent().equals(b.getPublicExponent());
	}

	private static JWKSet loadOrCreateKeyFile(Path path) throws IOException, JOSEException {
		Path normalized = path.toAbsolutePath().normalize();
		if (Files.isDirectory(normalized)) {
			throw new IllegalArgumentException("Signing key file path is a directory: " + normalized);
		}
		// Fast path: read directly when present so read-only secret mounts need no write access to the directory.
		if (Files.exists(normalized)) {
			return parseJwkSet(Files.readString(normalized, StandardCharsets.UTF_8), "signing key file " + normalized);
		}

		Path parent = normalized.getParent();
		if (parent != null) {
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
				Files.createLink(target, temp);
			}
			catch (FileAlreadyExistsException ignored) {
				// Another instance won the race; caller re-reads target.
			}
			catch (UnsupportedOperationException | FileSystemException e) {
				try {
					Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
				}
				catch (AtomicMoveNotSupportedException fallback) {
					try {
						Files.move(temp, target);
					}
					catch (FileAlreadyExistsException ignored) {
						// Another instance won the race; caller re-reads target.
					}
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
