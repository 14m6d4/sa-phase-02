package com.example.ticket.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Every request but health and metrics needs an access token from identity, verified locally: the JWKS is
 * fetched once and cached, so a forged or expired token is rejected without calling identity.
 * The token subject is the Customer id.
 */
@AutoConfiguration
public class AccessTokenSecurity {

	@Bean
	JwtDecoder jwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri) {
		return NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
	}

	@Bean
	SecurityFilterChain accessTokens(HttpSecurity http) {
		return http.authorizeHttpRequests(r -> r
				// Prometheus scrapes metrics on the VM's private address; the gateway does not route /actuator
				.requestMatchers("/actuator/health/**", "/actuator/prometheus").permitAll()
				.anyRequest().authenticated())
			.oauth2ResourceServer(o -> o.jwt(Customizer.withDefaults()))
			.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(c -> c.disable())
			.build();
	}
}
