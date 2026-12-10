package dev.hieunv.selling_ticket.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(
    name = "ticket_orders",
    indexes = @Index(name = "idx_ticket_orders_event_id", columnList = "eventId")
)
@Getter
@Setter
@NoArgsConstructor
public class TicketOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String eventId;

    @Column(nullable = false, length = 64)
    private String userId;

    @Column(nullable = false)
    private int quantity;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false, unique = true, length = 64)
    private String orderCode;

    public TicketOrder(String eventId, String userId, int quantity) {
        this.eventId = eventId;
        this.userId = userId;
        this.quantity = quantity;
        this.createdAt = Instant.now();
    }
}
