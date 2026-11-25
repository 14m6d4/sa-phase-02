package com.example.ticket.identity.adapter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.example.ticket.identity.domain.Accounts;
import com.example.ticket.identity.domain.Customers;
import com.example.ticket.identity.domain.LoginRateLimiter;
import com.example.ticket.identity.domain.PasswordHasher;
import com.example.ticket.identity.domain.RefreshTokens;
import com.example.ticket.identity.domain.TokenIssuer;
import com.example.ticket.identity.domain.TokenVerifier;

/** Builds the framework-free domain use cases from their adapters. */
@Configuration
class Wiring {

	@Bean
	Accounts accounts(Customers customers, TokenIssuer tokens, TokenVerifier verifier, RefreshTokens refreshTokens,
			LoginRateLimiter loginRateLimiter) {
		var bcrypt = new BCryptPasswordEncoder();
		return new Accounts(customers, new PasswordHasher() {

			@Override
			public String hash(String password) {
				return bcrypt.encode(password);
			}

			@Override
			public boolean matches(String password, String hash) {
				return bcrypt.matches(password, hash);
			}
		}, tokens, verifier, refreshTokens, loginRateLimiter);
	}
}
