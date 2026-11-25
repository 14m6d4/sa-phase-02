package com.example.ticket.identity.domain;

import java.util.UUID;

/** Verified claims extracted from an access token issued by identity. */
public record AuthenticatedSession(long customerId, UUID familyId) {
}
