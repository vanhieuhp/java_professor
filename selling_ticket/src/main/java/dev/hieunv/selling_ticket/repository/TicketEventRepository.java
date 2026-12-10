package dev.hieunv.selling_ticket.repository;

import dev.hieunv.selling_ticket.entity.TicketEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketEventRepository extends JpaRepository<TicketEvent, String> {

    // Update stock atomically in SQL to prevent lost updates under concurrent writes.
    @Modifying
    @Query("UPDATE TicketEvent e SET e.remainingStock = e.remainingStock - :qty "
         + "WHERE e.id = :eventId AND e.remainingStock >= :qty")
    int decrementStock(@Param("eventId") String eventId, @Param("qty") int qty);
}
