package com.example.ticket.sales;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuthenticationTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void customerHeaderWithoutTokenIsUnauthorized() {
		assertThat(order().header("X-Customer-Id", 1)).hasStatus(401);
	}

	@Test
	void rejectsForgedAndExpiredTokensWithoutCallingIdentity() {
		// a valid token loads the JWKS once; rejections must not fetch it again
		assertThat(order().header("Authorization", "Bearer " + TestTokens.access(1))).hasStatus(400);
		int fetches = TestTokens.accessJwksFetches.get();

		assertThat(order().header("Authorization", "Bearer " + TestTokens.forged(1))).hasStatus(401);
		assertThat(order().header("Authorization", "Bearer " + TestTokens.expired(1))).hasStatus(401);
		assertThat(TestTokens.accessJwksFetches.get()).isEqualTo(fetches);
	}

	@Test
	void tokenFromAnotherIssuerIsUnauthorized() {
		assertThat(order().header("Authorization", "Bearer " + TestTokens.otherIssuer(1))).hasStatus(401);
	}

	@Test
	void tokensWithoutAccessTokenTypeAreUnauthorized() {
		assertThat(order().header("Authorization", "Bearer " + TestTokens.withoutTokenType(1))).hasStatus(401);
		assertThat(order().header("Authorization", "Bearer " + TestTokens.withTokenType(1, "REFRESH"))).hasStatus(401);
		assertThat(order().header("Authorization", "Bearer " + TestTokens.withTokenType(1, 123))).hasStatus(401);
	}

	@Test
	void tokensWithAnUnknownKeyIdDoNotRefetchTheJwksOnEveryRequest() {
		assertThat(order().header("Authorization", "Bearer " + TestTokens.access(1))).hasStatus(400);
		int fetches = TestTokens.accessJwksFetches.get();

		for (int i = 0; i < 5; i++) {
			assertThat(order().header("Authorization", "Bearer " + TestTokens.unknownKey(1))).hasStatus(401);
		}
		// AccessTokenSecurity: an unknown key id refetches at most twice per 30 s, not on every request
		assertThat(TestTokens.accessJwksFetches.get()).isLessThanOrEqualTo(fetches + 2);
	}

	private MockMvcTester.MockMvcRequestBuilder order() {
		// an empty seat list: past authentication, the request itself is invalid (400)
		return mvc.post().uri("/api/v1/orders").contentType(MediaType.APPLICATION_JSON)
			.content("{\"eventId\":1,\"seatIds\":[]}");
	}
}
