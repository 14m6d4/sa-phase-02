package com.example.ticket.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fast, framework-free unit tests for the {@link Accounts} domain use case. */
class AccountsTest {

	private FakeCustomers customers;
	private FakeTokens tokens;
	private FakeRefreshTokens refreshTokens;
	private FakeRateLimiter rateLimiter;
	private AtomicInteger transactionCount;
	private Accounts accounts;

	@BeforeEach
	void setUp() {
		customers = new FakeCustomers();
		tokens = new FakeTokens();
		refreshTokens = new FakeRefreshTokens();
		rateLimiter = new FakeRateLimiter(10);
		transactionCount = new AtomicInteger();
		Transactions tx = new Transactions() {

			@Override
			public <T> T execute(Supplier<T> work) {
				transactionCount.incrementAndGet();
				return work.get();
			}
		};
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
		accounts = new Accounts(customers, hasher, tokens, tokens, refreshTokens, rateLimiter, tx);
	}

	@Test
	void registerNormalizesEmailRunsInTransactionAndIssuesAccessAndRefreshTokens() {
		Session session = accounts.register("  Alice@Example.COM ", "secret-pass-1", "Alice");

		assertThat(transactionCount.get()).isEqualTo(1);
		assertThat(session.customer().email()).isEqualTo("alice@example.com");
		assertThat(session.accessToken()).isNotBlank();
		assertThat(session.refreshToken()).isNotBlank();
		assertThat(accounts.currentCustomer(session.accessToken())).isEqualTo(session.customer());
	}

	@Test
	void registerRejectsCaseInsensitiveDuplicateOverlongNameAndOverlongEmail() {
		accounts.register("alice@example.com", "secret-pass-1", "Alice");

		assertThatThrownBy(() -> accounts.register("Alice@Example.COM", "secret-pass-2", "Alice"))
			.isInstanceOf(EmailTakenException.class)
			.hasMessage("registration could not be completed");
		assertThatThrownBy(() -> accounts.register("bob@example.com", "secret-pass-1", "N".repeat(256)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> accounts.register("bob@example.com", "secret-pass-1", "   "))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> accounts.register("a".repeat(243) + "@example.com", "secret-pass-1", "Bob"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void failedLoginRecordsFailureAndEleventhAttemptIsRateLimited() {
		accounts.register("alice@example.com", "secret-pass-1", "Alice");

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
		accounts.register("alice@example.com", "secret-pass-1", "Alice");

		for (int i = 0; i < 15; i++) {
			Session s = accounts.logIn("alice@example.com", "secret-pass-1", "203.0.113.11");
			assertThat(s.refreshToken()).isNotBlank();
		}
		assertThat(rateLimiter.failures).isEmpty();
	}

	@Test
	void refreshRotatesTokenAndReuseRevokesTheWholeFamily() {
		Session initial = accounts.register("alice@example.com", "secret-pass-1", "Alice");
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
	void logOutRevokesFamilyByRefreshTokenOrByActiveOrExpiredAccessToken() {
		Session first = accounts.register("alice@example.com", "secret-pass-1", "Alice");
		accounts.logOut(first.refreshToken(), null);
		assertThatThrownBy(() -> accounts.refresh(first.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> accounts.currentCustomer(first.accessToken()))
			.isInstanceOf(UnauthenticatedException.class);

		Session second = accounts.logIn("alice@example.com", "secret-pass-1", "203.0.113.12");
		String expiredAccessToken = "expired:" + second.accessToken();
		assertThatThrownBy(() -> accounts.currentCustomer(expiredAccessToken))
			.isInstanceOf(UnauthenticatedException.class);
		accounts.logOut(null, expiredAccessToken);
		assertThatThrownBy(() -> accounts.refresh(second.refreshToken()))
			.isInstanceOf(InvalidRefreshTokenException.class);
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
		public Optional<Customer> byId(long id) {
			return Optional.ofNullable(byId.get(id));
		}
	}

	private static final class FakeTokens implements TokenIssuer, TokenVerifier {

		@Override
		public String accessToken(Customer customer, UUID familyId) {
			return customer.id() + ":" + familyId;
		}

		@Override
		public Optional<AuthenticatedSession> verify(String accessToken) {
			if (accessToken.startsWith("expired:")) {
				return Optional.empty();
			}
			return parse(accessToken);
		}

		@Override
		public Optional<AuthenticatedSession> verifyIgnoringExpiry(String accessToken) {
			return parse(accessToken.startsWith("expired:") ? accessToken.substring(8) : accessToken);
		}

		private Optional<AuthenticatedSession> parse(String token) {
			String[] parts = token.split(":", 2);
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

		private final Set<UUID> activeFamilies = new HashSet<>();
		private final Map<String, Entry> tokens = new HashMap<>();

		@Override
		public IssuedRefreshToken issue(long customerId) {
			UUID familyId = UUID.randomUUID();
			activeFamilies.add(familyId);
			String raw = "rt-" + UUID.randomUUID();
			tokens.put(raw, new Entry(familyId, customerId, false));
			return new IssuedRefreshToken(familyId, raw);
		}

		@Override
		public Optional<RotatedRefreshToken> rotate(String rawToken) {
			Entry entry = tokens.get(rawToken);
			if (entry == null || !activeFamilies.contains(entry.familyId)) {
				return Optional.empty();
			}
			if (entry.used) {
				activeFamilies.remove(entry.familyId);
				return Optional.empty();
			}
			entry.used = true;
			String next = "rt-" + UUID.randomUUID();
			tokens.put(next, new Entry(entry.familyId, entry.customerId, false));
			return Optional.of(new RotatedRefreshToken(entry.customerId, entry.familyId, next));
		}

		@Override
		public boolean isFamilyActive(UUID familyId) {
			return activeFamilies.contains(familyId);
		}

		@Override
		public void revokeByToken(String rawToken) {
			Entry entry = tokens.get(rawToken);
			if (entry != null) {
				activeFamilies.remove(entry.familyId);
			}
		}

		@Override
		public void revokeFamily(UUID familyId) {
			activeFamilies.remove(familyId);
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
		public void checkAllowed(LoginTarget target) {
			if (failures.getOrDefault("a:" + target.account(), 0) >= limit
					|| (target.clientIp() != null && failures.getOrDefault("i:" + target.clientIp(), 0) >= limit)) {
				throw new TooManyLoginAttemptsException(60);
			}
		}

		@Override
		public void recordFailure(LoginTarget target) {
			int a = failures.merge("a:" + target.account(), 1, Integer::sum);
			int i = target.clientIp() == null ? 0 : failures.merge("i:" + target.clientIp(), 1, Integer::sum);
			if (a > limit || i > limit) {
				throw new TooManyLoginAttemptsException(60);
			}
		}
	}
}
