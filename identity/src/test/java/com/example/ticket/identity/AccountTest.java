package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccountTest {

	@Autowired
	MockMvcTester mvc;

	final String email = "c-" + UUID.randomUUID() + "@example.com";

	@Test
	void registerIssuesAFiveMinuteAccessTokenAndRefreshTokenVerifiableWithTheJwks() throws Exception {
		MvcTestResult registered = register(email, "secret1");
		assertThat(registered).hasStatus(201);

		Jwt token = verify(registered);
		assertThat(token.getSubject()).isEqualTo(field(registered, "$.user.id").toString());
		assertThat(token.getClaimAsString("iss")).isEqualTo("http://identity:8080");
		assertThat(token.getClaimAsString("role")).isEqualTo("CUSTOMER");
		assertThat(token.getClaimAsString("tokenType")).isEqualTo("ACCESS");
		assertThat(token.getClaimAsString("sid")).isNotBlank();
		assertThat(Duration.between(token.getIssuedAt(), token.getExpiresAt())).isEqualTo(Duration.ofMinutes(5));
		assertThat(registered).bodyJson().extractingPath("$.tokenType").isEqualTo("Bearer");
		assertThat(registered).bodyJson().extractingPath("$.refreshToken").asString().isNotBlank();
		assertThat(registered).bodyJson().extractingPath("$.user.role").isEqualTo("CUSTOMER");
	}

	@Test
	void registeringATakenEmailIsConflict() {
		assertThat(register(email, "secret1")).hasStatus(201);
		assertThat(register(email.toUpperCase(), "secret2")).hasStatus(409);
	}

	@Test
	void invalidRegistrationIsBadRequest() {
		assertThat(register("not-an-email", "secret1")).hasStatus(400);
		assertThat(register(email, "short")).hasStatus(400);
	}

	@Test
	void loginWithTheRightPasswordIssuesATokenForTheSameCustomer() throws Exception {
		MvcTestResult registered = register(email, "secret1");

		MvcTestResult loggedIn = login(email, "secret1", "198.51.100.1");
		assertThat(loggedIn).hasStatus(200);
		assertThat(verify(loggedIn).getSubject()).isEqualTo(verify(registered).getSubject());
		assertThat(loggedIn).bodyJson().extractingPath("$.refreshToken").asString().isNotBlank();
	}

	@Test
	void loginWithAWrongPasswordOrUnknownEmailIsUnauthorized() {
		register(email, "secret1");
		assertThat(login(email, "secret2", "198.51.100.2")).hasStatus(401);
		assertThat(login("nobody-" + email, "secret1", "198.51.100.3")).hasStatus(401);
	}

	@Test
	void meReturnsTheAuthenticatedCustomerAndRejectsUnauthenticatedRequests() throws Exception {
		MvcTestResult registered = register(email, "secret1");
		String accessToken = field(registered, "$.accessToken").toString();
		String refreshToken = field(registered, "$.refreshToken").toString();

		MvcTestResult me = mvc.get().uri("/api/v1/auth/me")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.exchange();
		assertThat(me).hasStatus(200);
		assertThat(me).bodyJson().extractingPath("$.email").isEqualTo(email);
		assertThat(me).bodyJson().extractingPath("$.role").isEqualTo("CUSTOMER");

		assertThat(mvc.get().uri("/api/v1/auth/me").exchange()).hasStatus(401);
		assertThat(mvc.get().uri("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + refreshToken)
			.exchange()).hasStatus(401);
		assertThat(mvc.get().uri("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer forged.jwt.token")
			.exchange()).hasStatus(401);
	}

	private Jwt verify(MvcTestResult result) throws Exception {
		String jwks = mvc.get().uri("/.well-known/jwks.json").exchange().getResponse().getContentAsString();
		RSAKey key = JWKSet.parse(jwks).getKeys().getFirst().toRSAKey();
		assertThat(key.isPrivate()).isFalse();
		return NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build().decode(field(result, "$.accessToken").toString());
	}

	private Object field(MvcTestResult result, String path) throws Exception {
		return JsonPath.read(result.getResponse().getContentAsString(), path);
	}

	private MvcTestResult register(String email, String password) {
		return mvc.post().uri("/api/v1/auth/register")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\",\"fullName\":\"Nguyen Van A\"}".formatted(email, password))
			.exchange();
	}

	private MvcTestResult login(String email, String password, String ip) {
		return mvc.post().uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password))
			.with(req -> {
				req.setRemoteAddr(ip);
				return req;
			})
			.exchange();
	}
}
