package dev.hieunv.selling_ticket.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "ticket_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class TicketEvent {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false)
    private int totalStock;

    @Column(nullable = false)
    private int remainingStock;
}
