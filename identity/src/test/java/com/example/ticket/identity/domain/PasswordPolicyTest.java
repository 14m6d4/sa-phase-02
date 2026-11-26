package com.example.ticket.identity.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

	@Test
	void acceptsPassphrasesAndMixedPasswordsWithinBcryptLimit() {
		assertThatCode(() -> PasswordPolicy.validate("smoke-password")).doesNotThrowAnyException();
		assertThatCode(() -> PasswordPolicy.validate("replay-password")).doesNotThrowAnyException();
		assertThatCode(() -> PasswordPolicy.validate("SecurityTest!123")).doesNotThrowAnyException();
		assertThatCode(() -> PasswordPolicy.validate("a".repeat(71) + "1")).doesNotThrowAnyException();
	}

	@Test
	void rejectsWeakShortSingleClassOrOverlongPasswordsWithoutEchoingThem() {
		String[] rejected = {
				null,
				"            ",
				"short",
				"123456",
				"secret1",
				"password123",
				"alllowercasepwd",
				"ALLUPPERCASEPWD",
				"123456789012",
				"------------",
				"a".repeat(72) + "1",
				"é".repeat(36) + "1" // 73 UTF-8 bytes > BCrypt's 72-byte ceiling
		};
		for (String candidate : rejected) {
			var thrown = assertThatThrownBy(() -> PasswordPolicy.validate(candidate))
				.isInstanceOf(IllegalArgumentException.class);
			if (candidate != null && !candidate.isBlank()) {
				thrown.message().doesNotContain(candidate);
			}
		}
	}
}
