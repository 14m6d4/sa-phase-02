package com.example.ticket.identity.domain;

public record Customer(long id, String email, String passwordHash, String fullName, String role) {
}
