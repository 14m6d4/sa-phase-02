package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;
import com.sun.net.httpserver.HttpServer;

/**
 * End-to-end Testcontainers tests for shared signing keys across scaled identity instances, restarts and key rotation
 * (#51).
 */
class SharedSigningKeyTest {

	private static final String ISSUER = "http://identity:8080";

	private static PostgreSQLContainer postgres;
	private static GenericContainer<?> redis;
	private static RestClient http;

	@TempDir
	Path tempDir;

	@BeforeAll
	static void startBackingServices() throws Exception {
		postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:18"));
		redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
		postgres.start();
		redis.start();
		try (Connection conn = DriverManager.getConnection(
				postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
				Statement stmt = conn.createStatement()) {
			stmt.execute("CREATE SCHEMA IF NOT EXISTS identity");
		}
		http = RestClient.builder().defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
	}

	@AfterAll
	static void stopBackingServices() {
		if (redis != null) {
			redis.stop();
		}
		if (postgres != null) {
			postgres.stop();
		}
	}

	@Test
	void twoScaledInstancesSharingKeyFileVerifyEachOthersTokensAndAcceptCrossInstanceRequests() throws Exception {
		Path sharedKeyFile = tempDir.resolve("scaled/jwks.json");
		Map<String, Object> keyProps = Map.of("identity.signing.key-file", sharedKeyFile.toString());

		CompletableFuture<ConfigurableApplicationContext> startA = CompletableFuture
			.supplyAsync(() -> startIdentity(keyProps));
		CompletableFuture<ConfigurableApplicationContext> startB = CompletableFuture
			.supplyAsync(() -> startIdentity(keyProps));

		ConfigurableApplicationContext instanceA = null;
		ConfigurableApplicationContext instanceB = null;
		try {
			instanceA = startA.join();
			instanceB = startB.join();
			int portA = apiPort(instanceA);
			int portB = apiPort(instanceB);

			String jwksA = fetchJwks(portA);
			String jwksB = fetchJwks(portB);
			assertPublicOnlyJwks(jwksA);
			assertPublicOnlyJwks(jwksB);
			assertThat(JWKSet.parse(jwksA).getKeys().getFirst().getKeyID())
				.isEqualTo(JWKSet.parse(jwksB).getKeys().getFirst().getKeyID());

			JwtDecoder decoderFromA = resourceServerDecoder("http://localhost:" + portA + "/.well-known/jwks.json");
			JwtDecoder decoderFromB = resourceServerDecoder("http://localhost:" + portB + "/.well-known/jwks.json");

			String email = AuthTestClient.uniqueEmail("scaled");
			ResponseEntity<String> registered = register(portA, email, "secret-pass-1");
			assertThat(registered.getStatusCode().value()).isEqualTo(201);
			String tokenFromA = jsonString(registered, "$.accessToken");
			String customerId = jsonString(registered, "$.user.id");

			// Token minted by instance A is verified via instance B's JWKS and accepted by instance B's /me
			Jwt decodedByB = decoderFromB.decode(tokenFromA);
			assertThat(decodedByB.getSubject()).isEqualTo(customerId);
			ResponseEntity<String> meOnB = me(portB, tokenFromA);
			assertThat(meOnB.getStatusCode().value()).isEqualTo(200);
			assertThat(jsonString(meOnB, "$.email")).isEqualTo(email);

			// Token minted by instance B is verified via instance A's JWKS and accepted by instance A's /me & /logout
			ResponseEntity<String> loggedInOnB = login(portB, email, "secret-pass-1");
			assertThat(loggedInOnB.getStatusCode().value()).isEqualTo(200);
			String tokenFromB = jsonString(loggedInOnB, "$.accessToken");
			String refreshFromB = jsonString(loggedInOnB, "$.refreshToken");

			Jwt decodedByA = decoderFromA.decode(tokenFromB);
			assertThat(decodedByA.getSubject()).isEqualTo(customerId);
			assertThat(me(portA, tokenFromB).getStatusCode().value()).isEqualTo(200);
			assertThat(logout(portA, tokenFromB).getStatusCode().value()).isEqualTo(200);
			assertThat(refresh(portB, refreshFromB).getStatusCode().value()).isEqualTo(401);
		}
		finally {
			closeQuietly(instanceA, startA);
			closeQuietly(instanceB, startB);
		}
	}

	@Test
	void restartingIdentityDoesNotRejectTokensIssuedBeforeTheRestart() throws Exception {
		Path sharedKeyFile = tempDir.resolve("restart/jwks.json");
		Map<String, Object> keyProps = Map.of("identity.signing.key-file", sharedKeyFile.toString());

		String email = AuthTestClient.uniqueEmail("restart");
		String tokenBeforeRestart;
		String customerId;
		String kidBeforeRestart;

		try (ConfigurableApplicationContext beforeRestart = startIdentity(keyProps)) {
			int port = apiPort(beforeRestart);
			kidBeforeRestart = JWKSet.parse(fetchJwks(port)).getKeys().getFirst().getKeyID();
			ResponseEntity<String> registered = register(port, email, "secret-pass-1");
			assertThat(registered.getStatusCode().value()).isEqualTo(201);
			tokenBeforeRestart = jsonString(registered, "$.accessToken");
			customerId = jsonString(registered, "$.user.id");
		}

		try (ConfigurableApplicationContext afterRestart = startIdentity(keyProps)) {
			int port = apiPort(afterRestart);
			String jwksAfter = fetchJwks(port);
			assertPublicOnlyJwks(jwksAfter);
			assertThat(JWKSet.parse(jwksAfter).getKeys().getFirst().getKeyID()).isEqualTo(kidBeforeRestart);

			JwtDecoder decoderAfterRestart = resourceServerDecoder(
					"http://localhost:" + port + "/.well-known/jwks.json");
			assertThat(decoderAfterRestart.decode(tokenBeforeRestart).getSubject()).isEqualTo(customerId);

			ResponseEntity<String> me = me(port, tokenBeforeRestart);
			assertThat(me.getStatusCode().value()).isEqualTo(200);
			assertThat(jsonString(me, "$.email")).isEqualTo(email);
			assertThat(logout(port, tokenBeforeRestart).getStatusCode().value()).isEqualTo(200);
		}
	}

	@Test
	void keyRotationAcceptsTokensSignedWithPreviousKeyUntilExpiryAcrossIdentityAndResourceServer() throws Exception {
		RSAKey key1 = new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
			.keyID("rot-key-1").generate();
		RSAKey key2 = new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
			.keyID("rot-key-2").generate();

		AtomicInteger activePort = new AtomicInteger();
		HttpServer jwksProxy = startJwksProxy(activePort);
		try {
			JwtDecoder resourceServerDecoder = resourceServerDecoder(
					"http://localhost:" + jwksProxy.getAddress().getPort() + "/.well-known/jwks.json");

			String email = AuthTestClient.uniqueEmail("rotate");
			String tokenFromKey1;
			String customerId;

			try (ConfigurableApplicationContext v1 = startIdentity(
					Map.of("identity.signing.jwks", new JWKSet(key1).toString(false)))) {
				int port1 = apiPort(v1);
				activePort.set(port1);

				ResponseEntity<String> registered = register(port1, email, "secret-pass-1");
				assertThat(registered.getStatusCode().value()).isEqualTo(201);
				tokenFromKey1 = jsonString(registered, "$.accessToken");
				customerId = jsonString(registered, "$.user.id");
				assertThat(resourceServerDecoder.decode(tokenFromKey1).getSubject()).isEqualTo(customerId);
			}

			// Rotate to key2 active while publishing key1 public key as previous
			String rotatedJwks = new JWKSet(List.of(key2, key1.toPublicJWK())).toString(false);
			try (ConfigurableApplicationContext v2 = startIdentity(Map.of("identity.signing.jwks", rotatedJwks))) {
				int port2 = apiPort(v2);
				activePort.set(port2);

				String publishedJwks = fetchJwks(port2);
				assertPublicOnlyJwks(publishedJwks);
				assertThat(JWKSet.parse(publishedJwks).getKeys())
					.extracting(JWK::getKeyID)
					.containsExactly("rot-key-2", "rot-key-1");

				ResponseEntity<String> loggedIn = login(port2, email, "secret-pass-1");
				assertThat(loggedIn.getStatusCode().value()).isEqualTo(200);
				String tokenFromKey2 = jsonString(loggedIn, "$.accessToken");

				// Resource server's cached decoder verifies old key, refetches for new key, and still accepts old key
				assertThat(resourceServerDecoder.decode(tokenFromKey1).getSubject()).isEqualTo(customerId);
				assertThat(resourceServerDecoder.decode(tokenFromKey2).getSubject()).isEqualTo(customerId);
				assertThat(resourceServerDecoder.decode(tokenFromKey1).getSubject()).isEqualTo(customerId);

				// Identity itself accepts both previous-key and active-key tokens on /me and /logout
				assertThat(me(port2, tokenFromKey1).getStatusCode().value()).isEqualTo(200);
				assertThat(me(port2, tokenFromKey2).getStatusCode().value()).isEqualTo(200);
				assertThat(logout(port2, tokenFromKey1).getStatusCode().value()).isEqualTo(200);
			}
		}
		finally {
			jwksProxy.stop(0);
		}
	}

	private static void closeQuietly(ConfigurableApplicationContext context,
			CompletableFuture<ConfigurableApplicationContext> future) {
		ConfigurableApplicationContext target = context;
		if (target == null) {
			try {
				target = future.join();
			}
			catch (Exception ignored) {
				return;
			}
		}
		if (target != null) {
			target.close();
		}
	}

	private static ConfigurableApplicationContext startIdentity(Map<String, Object> extraProps) {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("server.port", 0);
		props.put("management.server.port", 0);
		props.put("spring.datasource.url", postgres.getJdbcUrl());
		props.put("spring.datasource.username", postgres.getUsername());
		props.put("spring.datasource.password", postgres.getPassword());
		props.put("spring.data.redis.host", redis.getHost());
		props.put("spring.data.redis.port", redis.getMappedPort(6379));
		props.put("management.tracing.sampling.probability", 0.0);
		props.putAll(extraProps);
		String[] args = props.entrySet().stream()
			.map(e -> "--" + e.getKey() + "=" + e.getValue())
			.toArray(String[]::new);
		return new SpringApplicationBuilder(IdentityApplication.class).run(args);
	}

	private static int apiPort(ConfigurableApplicationContext context) {
		Integer port = context.getEnvironment().getProperty("local.server.port", Integer.class);
		assertThat(port).isNotNull().isPositive();
		return port;
	}

	private static String fetchJwks(int port) {
		ResponseEntity<String> response = http.get()
			.uri("http://localhost:" + port + "/.well-known/jwks.json")
			.retrieve()
			.toEntity(String.class);
		assertThat(response.getStatusCode().value()).isEqualTo(200);
		return response.getBody();
	}

	private static void assertPublicOnlyJwks(String jwksJson) throws Exception {
		JWKSet parsed = JWKSet.parse(jwksJson);
		assertThat(parsed.getKeys()).isNotEmpty();
		assertThat(parsed.getKeys()).allSatisfy(jwk -> assertThat(jwk.isPrivate()).isFalse());
		assertThat(jwksJson)
			.doesNotContain("\"d\"")
			.doesNotContain("\"p\"")
			.doesNotContain("\"q\"")
			.doesNotContain("\"dp\"")
			.doesNotContain("\"dq\"")
			.doesNotContain("\"qi\"");
	}

	/**
	 * Mirrors common-security's AccessTokenSecurity JwtDecoder setup. identity intentionally does not depend on
	 * common-security (which auto-configures a resource-server filter chain for every endpoint).
	 */
	private static JwtDecoder resourceServerDecoder(String jwkSetUri) throws Exception {
		JWKSource<SecurityContext> remote = JWKSourceBuilder.create(URI.create(jwkSetUri).toURL()).build();
		JWKSource<SecurityContext> keys = (selector, context) -> {
			try {
				return remote.get(selector, context);
			}
			catch (RateLimitReachedException e) {
				return List.of();
			}
		};
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(keys).build();
		OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
				JwtValidators.createDefaultWithIssuer(ISSUER),
				new JwtClaimValidator<Object>("tokenType", "ACCESS"::equals));
		decoder.setJwtValidator(validator);
		return decoder;
	}

	private static HttpServer startJwksProxy(AtomicInteger targetPort) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		server.createContext("/.well-known/jwks.json", exchange -> {
			byte[] body = fetchJwks(targetPort.get()).getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
		return server;
	}

	private static ResponseEntity<String> register(int port, String email, String password) {
		return http.post()
			.uri("http://localhost:" + port + "/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"email\":\"%s\",\"password\":\"%s\",\"fullName\":\"Test Customer\"}".formatted(email, password))
			.retrieve()
			.toEntity(String.class);
	}

	private static ResponseEntity<String> login(int port, String email, String password) {
		return http.post()
			.uri("http://localhost:" + port + "/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password))
			.retrieve()
			.toEntity(String.class);
	}

	private static ResponseEntity<String> me(int port, String accessToken) {
		return http.get()
			.uri("http://localhost:" + port + "/api/v1/auth/me")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.retrieve()
			.toEntity(String.class);
	}

	private static ResponseEntity<String> logout(int port, String accessToken) {
		return http.post()
			.uri("http://localhost:" + port + "/api/v1/auth/logout")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.retrieve()
			.toEntity(String.class);
	}

	private static ResponseEntity<String> refresh(int port, String refreshToken) {
		return http.post()
			.uri("http://localhost:" + port + "/api/v1/auth/refresh")
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"refreshToken\":\"%s\"}".formatted(refreshToken))
			.retrieve()
			.toEntity(String.class);
	}

	private static String jsonString(ResponseEntity<String> response, String path) {
		return JsonPath.read(response.getBody(), path).toString();
	}
}
