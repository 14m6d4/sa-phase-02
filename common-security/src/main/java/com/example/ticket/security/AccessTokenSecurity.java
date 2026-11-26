package com.example.ticket.security;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.List;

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

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;

/**
 * Every request but health and metrics needs an access token from identity, verified locally: the JWKS is
 * fetched once and cached, so a forged or expired token is rejected without calling identity. A token with an
 * unknown key id refetches the JWKS, at most twice per 30 s (Nimbus' rate limit, failed fetches included), and is
 * rejected as unsigned once that budget is spent, so forged key ids cannot make every request call identity. The
 * cost: after identity restarts with a new key, its tokens are rejected only while the budget is spent (e.g. by
 * forged key ids), until the 30 s window ends; a steady stream of forged key ids extends that.
 * The token must name identity's issuer (spring.security.oauth2.resourceserver.jwt.issuer-uri, one issuer; used
 * as a plain value, no discovery) and carry {@code tokenType: "ACCESS"}. The token subject is the Customer id;
 * its {@code role} claim (CUSTOMER or ADMIN) becomes the authority {@code ROLE_<role>}, and only ADMIN reaches
 * {@code /api/v1/admin/**}.
 */
@AutoConfiguration
public class AccessTokenSecurity {

	@Bean
	JwtDecoder jwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
			@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuer) throws MalformedURLException {
		JWKSource<SecurityContext> remote = JWKSourceBuilder.create(URI.create(jwkSetUri).toURL()).build();
		JWKSource<SecurityContext> keys = (selector, context) -> {
			try {
				return remote.get(selector, context);
			}
			catch (RateLimitReachedException e) {
				return List.of(); // no matching key: 401, not 500
			}
		};
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(keys).build();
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
