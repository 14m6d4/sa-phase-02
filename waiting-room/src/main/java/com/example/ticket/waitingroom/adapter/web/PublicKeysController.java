package com.example.ticket.waitingroom.adapter.web;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

/** The admission tokens' public key, for sales. The gateway does not route it: it is read inside the network. */
@RestController
class PublicKeysController {

	private final Map<String, Object> jwks;

	PublicKeysController(RSAKey admissionKey) {
		this.jwks = new JWKSet(admissionKey.toPublicJWK()).toJSONObject();
	}

	@GetMapping("/.well-known/jwks.json")
	Map<String, Object> jwks() {
		return jwks;
	}
}
