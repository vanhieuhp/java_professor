package dev.hieunv.selling_ticket.dto;

public record BuyTicketRequest(String eventId, String userId, int quantity) {
}
