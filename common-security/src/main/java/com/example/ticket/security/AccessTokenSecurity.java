package com.example.ticket.security;

import jakarta.servlet.DispatcherType;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Every request but health and metrics needs an access token from identity, verified locally against its JWKS
 * ({@link Jwks#bounded}), so a forged or expired token is rejected with 401 without calling identity.
 * The token must name identity's issuer (spring.security.oauth2.resourceserver.jwt.issuer-uri, one issuer; used
 * as a plain value, no discovery) and carry {@code tokenType: "ACCESS"}. The token subject is the Customer id;
 * its {@code role} claim (CUSTOMER or ADMIN) becomes the authority {@code ROLE_<role>}, and only ADMIN reaches
 * {@code /api/v1/admin/**}.
 */
@AutoConfiguration
public class AccessTokenSecurity {

	@Bean
	JwtDecoder jwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
			@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuer) {
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(Jwks.bounded(jwkSetUri)).build();
		OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
				JwtValidators.createDefaultWithIssuer(issuer),
				new JwtClaimValidator<Object>("tokenType", "ACCESS"::equals));
		decoder.setJwtValidator(validator);
		return decoder;
	}

	@Bean
	SecurityFilterChain accessTokens(HttpSecurity http) {
		var roles = new JwtGrantedAuthoritiesConverter();
		roles.setAuthoritiesClaimName("role");
		roles.setAuthorityPrefix("ROLE_");
		var tokens = new JwtAuthenticationConverter();
		tokens.setJwtGrantedAuthoritiesConverter(roles);
		return http.authorizeHttpRequests(r -> r
				// Allow servlet ERROR dispatches so an unhandled 400/500 on an authenticated request is not
				// masked as 401 by the stateless filter chain (S8).
				.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
				// Prometheus scrapes the management port (management.server.port), the only one published on
				// the VM's private address; these match there only, so the API port serves no actuator
				.requestMatchers(EndpointRequest.to("health", "prometheus")).permitAll()
				.requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
				.anyRequest().authenticated())
			.oauth2ResourceServer(o -> o.jwt(j -> j.jwtAuthenticationConverter(tokens)))
			.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(c -> c.disable())
			.build();
	}
}
