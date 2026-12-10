package dev.hieunv.selling_ticket.dto;

public record TicketStatsResponse(
    String eventId,
    int totalStock,
    long redisRemaining,
    int dbRemaining,
    long dbOrderCount,
    long dbSoldTickets,
    long rollbackCount,
    boolean consistent
) {
}
