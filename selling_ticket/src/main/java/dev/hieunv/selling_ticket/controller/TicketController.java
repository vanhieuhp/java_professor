package dev.hieunv.selling_ticket.controller;

import dev.hieunv.selling_ticket.dto.BuyTicketRequest;
import dev.hieunv.selling_ticket.dto.BuyTicketResponse;
import dev.hieunv.selling_ticket.dto.StreamHealthResponse;
import dev.hieunv.selling_ticket.dto.TicketStatsResponse;
import dev.hieunv.selling_ticket.service.TicketRedisService;
import dev.hieunv.selling_ticket.service.TicketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tickets")
@RequiredArgsConstructor
@Slf4j
public class TicketController {

    private final TicketService ticketService;
    private final TicketRedisService ticketRedisService;

    @PostMapping("/init")
    public ResponseEntity<String> init(@RequestParam String eventId, @RequestParam int stock) {
        log.info("POST /api/tickets/init eventId={} stock={}", eventId, stock);
        ticketService.initEvent(eventId, stock);
        return ResponseEntity.ok("Initialized event " + eventId + " with stock=" + stock);
    }

    @PostMapping("/buy")
    public ResponseEntity<BuyTicketResponse> buy(@RequestBody BuyTicketRequest request) {
        BuyTicketResponse response = ticketService.buyTicket(
                request.eventId(),
                request.userId(),
                request.quantity()
        );
        HttpStatus status = switch (response.status()) {
            case "ACCEPTED" -> HttpStatus.ACCEPTED;
            case "OUT_OF_STOCK" -> HttpStatus.CONFLICT;
            case "INVALID" -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        log.debug("POST /api/tickets/buy eventId={} userId={} -> {} ({})",
                request.eventId(), request.userId(), status.value(), response.status());
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/stream-health")
    public ResponseEntity<StreamHealthResponse> streamHealth() {
        return ResponseEntity.ok(ticketRedisService.getStreamHealth());
    }

    @GetMapping("/stats")
    public ResponseEntity<TicketStatsResponse> stats(@RequestParam String eventId) {
        TicketStatsResponse stats = ticketService.getStats(eventId);
        log.info("GET /api/tickets/stats eventId={} -> redisRemaining={}, dbRemaining={}, dbSold={}, consistent={}",
                eventId, stats.redisRemaining(), stats.dbRemaining(), stats.dbSoldTickets(), stats.consistent());
        return ResponseEntity.ok(stats);
    }
}
