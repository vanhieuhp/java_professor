package dev.hieunv.selling_ticket.repository;

import dev.hieunv.selling_ticket.entity.TicketOrder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketOrderRepository extends JpaRepository<TicketOrder, Long> {

    @Query("SELECT COALESCE(SUM(o.quantity), 0) FROM TicketOrder o WHERE o.eventId = :eventId")
    long sumQuantityByEventId(@Param("eventId") String eventId);

    long countByEventId(String eventId);

    @Modifying
    @Query("DELETE FROM TicketOrder o WHERE o.eventId = :eventId")
    void deleteByEventId(String eventId);
}
