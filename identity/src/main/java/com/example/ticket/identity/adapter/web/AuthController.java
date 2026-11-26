package com.example.ticket.identity.adapter.web;

import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.identity.adapter.token.RsaAccessTokens;
import com.example.ticket.identity.domain.Accounts;
import com.example.ticket.identity.domain.Customer;
import com.example.ticket.identity.domain.EmailTakenException;
import com.example.ticket.identity.domain.InvalidRefreshTokenException;
import com.example.ticket.identity.domain.LoginFailedException;
import com.example.ticket.identity.domain.PasswordPolicy;
import com.example.ticket.identity.domain.RateLimiterUnavailableException;
import com.example.ticket.identity.domain.Session;
import com.example.ticket.identity.domain.TooManyLoginAttemptsException;
import com.example.ticket.identity.domain.UnauthenticatedException;

import jakarta.servlet.http.HttpServletRequest;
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
	AuthResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest httpRequest) {
		return AuthResponse.from(accounts.logIn(request.email(), request.password(), httpRequest.getRemoteAddr()));
	}

	@PostMapping("/api/v1/auth/refresh")
	AuthResponse refresh(@Valid @RequestBody RefreshTokenRequest request) {
		return AuthResponse.from(accounts.refresh(request.refreshToken()));
	}

	@PostMapping("/api/v1/auth/logout")
	LogoutResponse logout(@RequestBody(required = false) LogoutRequest request,
			@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		accounts.logOut(request == null ? null : request.refreshToken(), bearerToken(authorization));
		return new LogoutResponse("Logged out successfully");
	}

	@GetMapping("/api/v1/auth/me")
	UserResponse me(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
		return UserResponse.from(accounts.currentCustomer(bearerToken(authorization)));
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

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler({ MethodArgumentNotValidException.class, HttpMessageNotReadableException.class })
	ProblemDetail validationFailed() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "invalid request");
	}

	@ExceptionHandler({ LoginFailedException.class, InvalidRefreshTokenException.class, UnauthenticatedException.class })
	ProblemDetail unauthorized(RuntimeException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, e.getMessage());
	}

	@ExceptionHandler(TooManyLoginAttemptsException.class)
	ResponseEntity<ProblemDetail> rateLimited(TooManyLoginAttemptsException e) {
		ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
			.header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()))
			.body(body);
	}

	@ExceptionHandler(RateLimiterUnavailableException.class)
	ResponseEntity<ProblemDetail> rateLimiterUnavailable(RateLimiterUnavailableException e) {
		ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
			.header(HttpHeaders.RETRY_AFTER, "1")
			.body(body);
	}

	private static String bearerToken(String authorization) {
		if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
			return null;
		}
		String token = authorization.substring(7).trim();
		return token.isEmpty() ? null : token;
	}

	record RegisterRequest(@NotBlank @Email @Size(max = Accounts.MAX_EMAIL_LENGTH) String email,
			@NotBlank @Size(min = PasswordPolicy.MIN_LENGTH, max = PasswordPolicy.MAX_UTF8_BYTES) String password,
			@NotBlank @Size(max = Accounts.MAX_FULL_NAME_LENGTH) String fullName) {
	}

	record LoginRequest(@NotBlank String email, @NotBlank String password) {
	}

	record RefreshTokenRequest(@NotBlank String refreshToken) {
	}

	record LogoutRequest(String refreshToken) {
	}

	record LogoutResponse(String message) {
	}

	record AuthResponse(String accessToken, String refreshToken, String tokenType, UserResponse user) {

		static AuthResponse from(Session session) {
			return new AuthResponse(session.accessToken(), session.refreshToken(), "Bearer",
					UserResponse.from(session.customer()));
		}
	}

	record UserResponse(long id, String email, String fullName, String role) {

		static UserResponse from(Customer c) {
			return new UserResponse(c.id(), c.email(), c.fullName(), c.role());
		}
	}
}
