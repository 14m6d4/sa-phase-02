package com.example.ticket.catalogue.domain;

public record SeatView(long id, int rowIndex, int seatNumber, SeatStatus status) {
}
