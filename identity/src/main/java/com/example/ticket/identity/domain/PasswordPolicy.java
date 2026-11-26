package com.example.ticket.identity.domain;

import java.nio.charset.StandardCharsets;

/**
 * Enforces the Customer registration password policy (S6): at least 12 characters, at most 72 UTF-8 bytes
 * (BCrypt's input ceiling), and at least two character categories so trivial single-class passwords are rejected
 * without blocking passphrases. Never echoes the candidate password in error messages.
 */
public final class PasswordPolicy {

	public static final int MIN_LENGTH = 12;
	public static final int MAX_UTF8_BYTES = 72;

	private PasswordPolicy() {
	}

	public static void validate(String password) {
		if (password == null || password.isBlank()) {
			throw new IllegalArgumentException("password must not be blank");
		}
		if (password.length() < MIN_LENGTH || password.getBytes(StandardCharsets.UTF_8).length > MAX_UTF8_BYTES) {
			throw new IllegalArgumentException(
					"password must be between " + MIN_LENGTH + " characters and " + MAX_UTF8_BYTES + " bytes");
		}
		boolean hasLower = false;
		boolean hasUpper = false;
		boolean hasDigit = false;
		boolean hasOther = false;
		for (int i = 0; i < password.length();) {
			int cp = password.codePointAt(i);
			if (Character.isLowerCase(cp)) {
				hasLower = true;
			}
			else if (Character.isUpperCase(cp)) {
				hasUpper = true;
			}
			else if (Character.isDigit(cp)) {
				hasDigit = true;
			}
			else {
				hasOther = true;
			}
			i += Character.charCount(cp);
		}
		int categories = (hasLower ? 1 : 0) + (hasUpper ? 1 : 0) + (hasDigit ? 1 : 0) + (hasOther ? 1 : 0);
		if (categories < 2) {
			throw new IllegalArgumentException("password must include at least two character types");
		}
	}
}
