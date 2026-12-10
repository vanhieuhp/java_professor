package dev.hieunv.selling_ticket.service;

import dev.hieunv.selling_ticket.dto.BuyTicketResponse;
import dev.hieunv.selling_ticket.dto.TicketStatsResponse;
import dev.hieunv.selling_ticket.entity.TicketEvent;
import dev.hieunv.selling_ticket.entity.TicketOrder;
import dev.hieunv.selling_ticket.repository.TicketEventRepository;
import dev.hieunv.selling_ticket.repository.TicketOrderRepository;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class TicketService {

    private final TicketRedisService ticketRedisService;
    private final TicketPersistenceService ticketPersistenceService;
    private final TicketEventRepository ticketEventRepository;
    private final TicketOrderRepository ticketOrderRepository;

    private final ConcurrentHashMap<String, AtomicLong> rollbackCounters = new ConcurrentHashMap<>();

    public void initEvent(String eventId, int stock) {
        ticketPersistenceService.initEvent(eventId, stock);
        ticketRedisService.initStock(eventId, stock);
        rollbackCounters.put(eventId, new AtomicLong(0));
        log.info("Initialized eventId={} with stock={} in Postgres and Redis", eventId, stock);
    }

    // Reserve stock in Redis outside any DB transaction so rejected requests never open a DB connection.
    public BuyTicketResponse buyTicket(String eventId, String userId, int quantity) {
        if (quantity <= 0) {
            log.warn("Invalid buy request: eventId={}, userId={}, quantity={}", eventId, userId, quantity);
            return new BuyTicketResponse("INVALID", "Quantity must be positive", null, null);
        }

        String orderCode = UUID.randomUUID().toString();
        long remaining = ticketRedisService.reserveAndEnqueue(orderCode, eventId, userId, quantity);
        if (remaining < 0) {
            log.debug("Out of stock: eventId={}, userId={}, quantity={}", eventId, userId, quantity);
            return new BuyTicketResponse("OUT_OF_STOCK", "Tickets sold out", null, 0L);
        }
        log.debug("Order accepted: orderCode={}, eventId={}, userId={}, qty={}, redisRemaining={}",
                orderCode, eventId, userId, quantity, remaining);
        return new BuyTicketResponse("ACCEPTED", "Order queued: " + orderCode, null, remaining);
    }

    public TicketStatsResponse getStats(String eventId) {
        TicketEvent event = ticketEventRepository.findById(eventId)
            .orElseThrow(() -> new IllegalArgumentException("Event not found: " + eventId));

        long redisRemaining = ticketRedisService.getRemainingStock(eventId);
        long dbOrderCount = ticketOrderRepository.countByEventId(eventId);
        long dbSoldTickets = ticketOrderRepository.sumQuantityByEventId(eventId);
        long rollbacks = rollbackCounters.getOrDefault(eventId, new AtomicLong(0)).get();

        boolean consistent = redisRemaining >= 0
            && (redisRemaining + dbSoldTickets == event.getTotalStock())
            && (event.getRemainingStock() == redisRemaining);

        return new TicketStatsResponse(
            eventId,
            event.getTotalStock(),
            redisRemaining,
            event.getRemainingStock(),
            dbOrderCount,
            dbSoldTickets,
            rollbacks,
            consistent
        );
    }
}
