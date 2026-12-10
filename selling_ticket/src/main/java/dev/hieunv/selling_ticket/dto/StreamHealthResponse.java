package dev.hieunv.selling_ticket.dto;

import java.util.Map;

public record StreamHealthResponse(
        long streamLength,
        long pendingCount,
        Map<String, Long> pendingByConsumer,
        long dlqLength
) {
}
