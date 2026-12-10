package dev.hieunv.selling_ticket.dto;

public record BuyTicketResponse(
    String status,
    String message,
    Long orderId,
    Long redisRemaining
) {
}
