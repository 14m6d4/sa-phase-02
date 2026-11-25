package com.example.ticket.identity.domain;

public record Session(Customer customer, String accessToken, String refreshToken) {
}
