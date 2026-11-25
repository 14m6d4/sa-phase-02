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
		MvcTestResult registered = client.register(email, "secret1");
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
	void registeringATakenEmailIsConflict() {
		assertThat(client.register(email, "secret1")).hasStatus(201);
		assertThat(client.register(email.toUpperCase(), "secret2")).hasStatus(409);
	}

	@Test
	void invalidRegistrationIsBadRequest() {
		assertThat(client.register("not-an-email", "secret1")).hasStatus(400);
		assertThat(client.register(email, "short")).hasStatus(400);
	}

	@Test
	void loginWithTheRightPasswordIssuesATokenForTheSameCustomer() throws Exception {
		MvcTestResult registered = client.register(email, "secret1");

		MvcTestResult loggedIn = client.login(email, "secret1", "198.51.100.1");
		assertThat(loggedIn).hasStatus(200);
		assertThat(client.verifyJwt(AuthTestClient.stringField(loggedIn, "$.accessToken")).getSubject())
			.isEqualTo(client.verifyJwt(AuthTestClient.stringField(registered, "$.accessToken")).getSubject());
		assertThat(loggedIn).bodyJson().extractingPath("$.refreshToken").asString().isNotBlank();
	}

	@Test
	void loginWithAWrongPasswordOrUnknownEmailIsUnauthorized() {
		client.register(email, "secret1");
		assertThat(client.login(email, "secret2", "198.51.100.2")).hasStatus(401);
		assertThat(client.login("nobody-" + email, "secret1", "198.51.100.3")).hasStatus(401);
	}

	@Test
	void meReturnsTheAuthenticatedCustomerAndRejectsUnauthenticatedRequests() throws Exception {
		MvcTestResult registered = client.register(email, "secret1");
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
