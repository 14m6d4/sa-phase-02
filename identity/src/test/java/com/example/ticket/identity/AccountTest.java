package com.example.ticket.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccountTest {

	@Autowired
	MockMvcTester mvc;

	private AuthTestClient client;
	private String email;

	@BeforeEach
	void setUp() {
		client = new AuthTestClient(mvc);
		email = AuthTestClient.uniqueEmail("c");
	}

	@Test
	void registerIssuesAFiveMinuteAccessTokenAndRefreshTokenVerifiableWithTheJwks() throws Exception {
		MvcTestResult registered = client.register(email, "secret-pass-1");
		assertThat(registered).hasStatus(201);

		Jwt token = client.verifyJwt(AuthTestClient.stringField(registered, "$.accessToken"));
		assertThat(token.getSubject()).isEqualTo(AuthTestClient.stringField(registered, "$.user.id"));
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
	void registeringATakenEmailIsGenericConflictWithoutLeakingEmailOrExistence() throws Exception {
		MvcTestResult first = client.register(email, "secret-pass-1");
		assertThat(first).hasStatus(201);
		String customerId = AuthTestClient.stringField(first, "$.user.id");

		MvcTestResult duplicate = client.register(email.toUpperCase(), "secret-pass-2");
		assertThat(duplicate).hasStatus(409);
		String body = duplicate.getResponse().getContentAsString();
		assertThat(duplicate).bodyJson().extractingPath("$.detail").isEqualTo("registration could not be completed");
		assertThat(body.toLowerCase())
			.doesNotContain(email.toLowerCase())
			.doesNotContain("already")
			.doesNotContain("exists")
			.doesNotContain("registered")
			.doesNotContain("taken");
		assertThat(body).doesNotContain(customerId).doesNotContain("Exception");
	}

	@Test
	void invalidRegistrationAndWeakPasswordsAreBadRequestWithoutEchoingSecrets() throws Exception {
		assertThat(client.register("not-an-email", "secret-pass-1")).hasStatus(400);
		assertThat(client.register(email, "short")).hasStatus(400);
		assertThat(client.register(email, "secret1")).hasStatus(400);

		String singleClass = "alllowercasepassword";
		MvcTestResult weak = client.register(email, singleClass);
		assertThat(weak).hasStatus(400);
		assertThat(weak.getResponse().getContentAsString()).doesNotContain(singleClass).doesNotContain("Exception");

		assertThat(client.register(email, "123456789012")).hasStatus(400);
		assertThat(client.register(email, "a".repeat(72) + "1")).hasStatus(400);
		assertThat(client.register(email, "é".repeat(36) + "1")).hasStatus(400);

		MvcTestResult malformed = mvc.post().uri("/api/v1/auth/register")
			.contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{not-json").exchange();
		assertThat(malformed).hasStatus(400).bodyJson().extractingPath("$.detail").isEqualTo("invalid request");
		assertThat(malformed.getResponse().getContentAsString()).doesNotContain("Exception");
	}

	@Test
	void mixedCaseDuplicateEmailReturns409AndOverlongNamesOrEmailsReturn400() throws Exception {
		String base = "alice-" + java.util.UUID.randomUUID() + "@example.com";
		assertThat(client.register(base, "secret-pass-1", "Alice")).hasStatus(201);

		String mixedCase = "Alice" + base.substring(5).replace("@example.com", "@Example.COM");
		MvcTestResult conflict = client.register(mixedCase, "secret-pass-2", "Alice");
		assertThat(conflict).hasStatus(409);
		assertThat(conflict).bodyJson().extractingPath("$.detail").isEqualTo("registration could not be completed");

		MvcTestResult name300 = client.register(AuthTestClient.uniqueEmail("a3"), "secret-pass-1", "N".repeat(300));
		assertThat(name300).hasStatus(400);
		assertThat(name300.getResponse().getContentAsString()).doesNotContain("Exception");

		assertThat(client.register(AuthTestClient.uniqueEmail("a3"), "secret-pass-1", "N".repeat(256))).hasStatus(400);
		assertThat(client.register(AuthTestClient.uniqueEmail("a3"), "secret-pass-1", "N".repeat(255))).hasStatus(201);

		String overlongEmail = "a".repeat(244) + "@example.com"; // 256 chars > 254
		MvcTestResult longEmail = client.register(overlongEmail, "secret-pass-1", "Alice");
		assertThat(longEmail).hasStatus(400);
		assertThat(longEmail.getResponse().getContentAsString()).doesNotContain("Exception");
	}

	@Test
	void loginWithTheRightPasswordIssuesATokenForTheSameCustomer() throws Exception {
		MvcTestResult registered = client.register(email, "secret-pass-1");

		MvcTestResult loggedIn = client.login(email, "secret-pass-1", "198.51.100.1");
		assertThat(loggedIn).hasStatus(200);
		assertThat(client.verifyJwt(AuthTestClient.stringField(loggedIn, "$.accessToken")).getSubject())
			.isEqualTo(client.verifyJwt(AuthTestClient.stringField(registered, "$.accessToken")).getSubject());
		assertThat(loggedIn).bodyJson().extractingPath("$.refreshToken").asString().isNotBlank();
	}

	@Test
	void loginWithAWrongPasswordOrUnknownEmailIsUnauthorized() {
		client.register(email, "secret-pass-1");
		assertThat(client.login(email, "secret-pass-2", "198.51.100.2")).hasStatus(401);
		assertThat(client.login("nobody-" + email, "secret-pass-1", "198.51.100.3")).hasStatus(401);
	}

	@Test
	void meReturnsTheAuthenticatedCustomerAndRejectsUnauthenticatedRequests() throws Exception {
		MvcTestResult registered = client.register(email, "secret-pass-1");
		String accessToken = AuthTestClient.stringField(registered, "$.accessToken");
		String refreshToken = AuthTestClient.stringField(registered, "$.refreshToken");

		MvcTestResult me = client.me(accessToken);
		assertThat(me).hasStatus(200);
		assertThat(me).bodyJson().extractingPath("$.email").isEqualTo(email);
		assertThat(me).bodyJson().extractingPath("$.role").isEqualTo("CUSTOMER");

		assertThat(mvc.get().uri("/api/v1/auth/me").exchange()).hasStatus(401);
		assertThat(client.me(refreshToken)).hasStatus(401);
		assertThat(client.me("forged.jwt.token")).hasStatus(401);
	}
}
