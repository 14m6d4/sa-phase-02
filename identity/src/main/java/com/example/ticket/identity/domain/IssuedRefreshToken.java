package com.example.ticket.identity.domain;

import java.util.UUID;

/** A newly issued opaque refresh token and the family it belongs to. */
public record IssuedRefreshToken(UUID familyId, String token) {
}
