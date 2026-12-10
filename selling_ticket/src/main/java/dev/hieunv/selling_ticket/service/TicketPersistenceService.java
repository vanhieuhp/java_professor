package dev.hieunv.selling_ticket.service;

import dev.hieunv.selling_ticket.entity.TicketEvent;
import dev.hieunv.selling_ticket.entity.TicketOrder;
import dev.hieunv.selling_ticket.repository.TicketEventRepository;
import dev.hieunv.selling_ticket.repository.TicketOrderRepository;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class TicketPersistenceService {

    private final TicketEventRepository ticketEventRepository;
    private final TicketOrderRepository ticketOrderRepository;

    @Transactional
    public void initEvent(String eventId, int stock) {
        ticketOrderRepository.deleteByEventId(eventId);
        ticketEventRepository.save(new TicketEvent(eventId, stock, stock));
        log.info("Postgres event initialized: eventId={} stock={}", eventId, stock);
    }

}
