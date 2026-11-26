package com.example.ticket.waitingroom.adapter.web;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ticket.waitingroom.adapter.token.RsaAdmissionTokens;

/** The admission tokens' public key, for sales. The gateway does not route it: it is read inside the network. */
@RestController
class PublicKeysController {

	private final RsaAdmissionTokens tokens;

	PublicKeysController(RsaAdmissionTokens tokens) {
		this.tokens = tokens;
	}

	@GetMapping("/.well-known/jwks.json")
	Map<String, Object> jwks() {
		return tokens.publicKeys().toJSONObject();
	}
}
