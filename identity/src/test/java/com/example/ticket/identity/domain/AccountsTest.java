package com.example.ticket.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fast, framework-free unit tests for the {@link Accounts} domain use case. */
class AccountsTest {

	private FakeCustomers customers;
	private FakeTokens tokens;
	private FakeRefreshTokens refreshTokens;
	private FakeRateLimiter rateLimiter;
	private Accounts accounts;

	@BeforeEach
	void setUp() {
		customers = new FakeCustomers();
		tokens = new FakeTokens();
		refreshTokens = new FakeRefreshTokens(customers);
		rateLimiter = new FakeRateLimiter(10);
		PasswordHasher hasher = new PasswordHasher() {

			@Override
			public String hash(String password) {
				return "h:" + password;
			}

			@Override
			public boolean matches(String password, String hash) {
				return ("h:" + password).equals(hash);
			}
		};
		accounts = new Accounts(customers, hasher, tokens, tokens, refreshTokens, rateLimiter);
	}

	@Test
	void registerNormalizesEmailAndIssuesAccessAndRefreshTokens() {
		Session session = accounts.register("  Alice@Example.COM ", "secret1", "Alice");

		assertThat(session.customer().email()).isEqualTo("alice@example.com");
		assertThat(session.accessToken()).isNotBlank();
		assertThat(session.refreshToken()).isNotBlank();
		assertThat(accounts.currentCustomer(session.accessToken())).isEqualTo(session.customer());
	}

	@Test
	void failedLoginRecordsFailureAndEleventhAttemptIsRateLimited() {
		accounts.register("alice@example.com", "secret1", "Alice");

		for (int i = 0; i < 10; i++) {
			assertThatThrownBy(() -> accounts.logIn("ALICE@example.com", "wrong", "203.0.113.10"))
				.isInstanceOf(LoginFailedException.class);
		}
		assertThatThrownBy(() -> accounts.logIn("alice@example.com", "wrong", "203.0.113.10"))
			.isInstanceOf(TooManyLoginAttemptsException.class)
			.extracting(e -> ((TooManyLoginAttemptsException) e).retryAfterSeconds())
			.isEqualTo(60L);
	}

	@Test
	void successfulLoginDoesNotConsumeFailureQuota() {
		accounts.register("alice@example.com", "secret1", "Alice");

		for (int i = 0; i < 15; i++) {
			Session s = accounts.logIn("alice@example.com", "secret1", "203.0.113.11");
			assertThat(s.refreshToken()).isNotBlank();
		}
		assertThat(rateLimiter.failures).isEmpty();
	}

	@Test
	void refreshRotatesTokenAndReuseRevokesTheWholeFamily() {
		Session initial = accounts.register("alice@example.com", "secret1", "Alice");
		Session rotated = accounts.refresh(initial.refreshToken());

		assertThat(rotated.refreshToken()).isNotEqualTo(initial.refreshToken());
		assertThat(accounts.currentCustomer(rotated.accessToken())).isEqualTo(initial.customer());

		assertThatThrownBy(() -> accounts.refresh(initial.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> accounts.refresh(rotated.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> accounts.currentCustomer(rotated.accessToken()))
			.isInstanceOf(UnauthenticatedException.class);
	}

	@Test
	void logOutRevokesFamilyByRefreshTokenOrAccessToken() {
		Session first = accounts.register("alice@example.com", "secret1", "Alice");
		accounts.logOut(first.refreshToken(), null);
		assertThatThrownBy(() -> accounts.refresh(first.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> accounts.currentCustomer(first.accessToken()))
			.isInstanceOf(UnauthenticatedException.class);

		Session second = accounts.logIn("alice@example.com", "secret1", "203.0.113.12");
		accounts.logOut(null, second.accessToken());
		assertThatThrownBy(() -> accounts.refresh(second.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> accounts.currentCustomer(second.accessToken()))
			.isInstanceOf(UnauthenticatedException.class);
	}

	@Test
	void currentCustomerRejectsBlankOrInvalidToken() {
		assertThatThrownBy(() -> accounts.currentCustomer(null)).isInstanceOf(UnauthenticatedException.class);
		assertThatThrownBy(() -> accounts.currentCustomer("  ")).isInstanceOf(UnauthenticatedException.class);
		assertThatThrownBy(() -> accounts.currentCustomer("forged")).isInstanceOf(UnauthenticatedException.class);
	}

	private static final class FakeCustomers implements Customers {

		private long nextId = 1;
		private final Map<String, Customer> byEmail = new HashMap<>();
		private final Map<Long, Customer> byId = new HashMap<>();
		private final Set<UUID> revokedFamilies = new HashSet<>();

		@Override
		public Customer add(String email, String passwordHash, String fullName) {
			if (byEmail.containsKey(email)) {
				throw new EmailTakenException();
			}
			Customer customer = new Customer(nextId++, email, passwordHash, fullName, "CUSTOMER");
			byEmail.put(email, customer);
			byId.put(customer.id(), customer);
			return customer;
		}

		@Override
		public Optional<Customer> byEmail(String email) {
			return Optional.ofNullable(byEmail.get(email));
		}

		@Override
		public Optional<Customer> byActiveSession(long customerId, UUID familyId) {
			if (revokedFamilies.contains(familyId)) {
				return Optional.empty();
			}
			return Optional.ofNullable(byId.get(customerId));
		}
	}

	private static final class FakeTokens implements TokenIssuer, TokenVerifier {

		@Override
		public String accessToken(Customer customer, UUID familyId) {
			return customer.id() + ":" + familyId;
		}

		@Override
		public Optional<AuthenticatedSession> verify(String accessToken) {
			String[] parts = accessToken.split(":", 2);
			if (parts.length != 2) {
				return Optional.empty();
			}
			try {
				return Optional.of(new AuthenticatedSession(Long.parseLong(parts[0]), UUID.fromString(parts[1])));
			}
			catch (IllegalArgumentException e) {
				return Optional.empty();
			}
		}
	}

	private static final class FakeRefreshTokens implements RefreshTokens {

		private final FakeCustomers customers;
		private final Map<String, Entry> tokens = new HashMap<>();

		FakeRefreshTokens(FakeCustomers customers) {
			this.customers = customers;
		}

		@Override
		public IssuedRefreshToken issue(long customerId) {
			UUID familyId = UUID.randomUUID();
			String raw = "rt-" + UUID.randomUUID();
			tokens.put(raw, new Entry(familyId, customerId, false));
			return new IssuedRefreshToken(familyId, raw);
		}

		@Override
		public RotationResult rotate(String rawToken) {
			Entry entry = tokens.get(rawToken);
			if (entry == null || customers.revokedFamilies.contains(entry.familyId)) {
				return new RotationResult.Invalid();
			}
			if (entry.used) {
				customers.revokedFamilies.add(entry.familyId);
				return new RotationResult.Reused();
			}
			entry.used = true;
			String next = "rt-" + UUID.randomUUID();
			tokens.put(next, new Entry(entry.familyId, entry.customerId, false));
			Customer customer = customers.byId.get(entry.customerId);
			return customer == null ? new RotationResult.Invalid()
					: new RotationResult.Rotated(customer, entry.familyId, next);
		}

		@Override
		public void revokeByToken(String rawToken) {
			Entry entry = tokens.get(rawToken);
			if (entry != null) {
				customers.revokedFamilies.add(entry.familyId);
			}
		}

		@Override
		public void revokeFamily(UUID familyId) {
			customers.revokedFamilies.add(familyId);
		}

		private static final class Entry {

			final UUID familyId;
			final long customerId;
			boolean used;

			Entry(UUID familyId, long customerId, boolean used) {
				this.familyId = familyId;
				this.customerId = customerId;
				this.used = used;
			}
		}
	}

	private static final class FakeRateLimiter implements LoginRateLimiter {

		private final int limit;
		private final Map<String, Integer> failures = new HashMap<>();

		FakeRateLimiter(int limit) {
			this.limit = limit;
		}

		@Override
		public void checkAllowed(String normalizedEmail, String clientIp) {
			if (failures.getOrDefault("a:" + normalizedEmail, 0) >= limit
					|| failures.getOrDefault("i:" + clientIp, 0) >= limit) {
				throw new TooManyLoginAttemptsException(60);
			}
		}

		@Override
		public void recordFailure(String normalizedEmail, String clientIp) {
			int a = failures.merge("a:" + normalizedEmail, 1, Integer::sum);
			int i = failures.merge("i:" + clientIp, 1, Integer::sum);
			if (a > limit || i > limit) {
				throw new TooManyLoginAttemptsException(60);
			}
		}
	}
}
