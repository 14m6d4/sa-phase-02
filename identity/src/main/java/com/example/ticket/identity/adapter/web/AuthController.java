package com.example.ticket.identity.adapter.web;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.identity.adapter.token.RsaAccessTokens;
import com.example.ticket.identity.domain.Accounts;
import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.EmailTakenException;
import com.example.ticket.identity.domain.LoginFailedException;
import com.example.ticket.identity.domain.Session;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@RestController
class AuthController {

	private final Accounts accounts;
	private final RsaAccessTokens tokens;

	AuthController(Accounts accounts, RsaAccessTokens tokens) {
		this.accounts = accounts;
		this.tokens = tokens;
	}

	@PostMapping("/api/v1/auth/register")
	@ResponseStatus(HttpStatus.CREATED)
	AuthResponse register(@Valid @RequestBody RegisterRequest request) {
		return AuthResponse.from(accounts.register(request.email(), request.password(), request.fullName()));
	}

	@PostMapping("/api/v1/auth/login")
	AuthResponse login(@Valid @RequestBody LoginRequest request) {
		return AuthResponse.from(accounts.logIn(request.email(), request.password()));
	}

	/** Every service verifies access tokens locally against these keys (common-security). */
	@GetMapping("/.well-known/jwks.json")
	Map<String, Object> jwks() {
		return tokens.publicKeys().toJSONObject();
	}

	@ExceptionHandler(EmailTakenException.class)
	ProblemDetail taken(EmailTakenException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

	@ExceptionHandler(LoginFailedException.class)
	ProblemDetail failed(LoginFailedException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, e.getMessage());
	}

	record RegisterRequest(@NotBlank @Email String email, @NotBlank @Size(min = 6, max = 72) String password,
			@NotBlank String fullName) {
	}

	record LoginRequest(@NotBlank String email, @NotBlank String password) {
	}

	// ponytail: no refreshToken until "rotate refresh tokens and rate-limit logins" (#32)
	record AuthResponse(String accessToken, String tokenType, UserResponse user) {

		static AuthResponse from(Session session) {
			return new AuthResponse(session.accessToken(), "Bearer", UserResponse.from(session.customer()));
		}
	}

	record UserResponse(long id, String email, String fullName, String role) {

		static UserResponse from(Customer c) {
			return new UserResponse(c.id(), c.email(), c.fullName(), c.role());
		}
	}
}
