package com.speedbet.api.payment.payteller;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One processed kevPay webhook event id — delivery is at-least-once,
 * so a replayed event.id no-ops against this row. New table arrives
 * via Hibernate ddl-auto=update — no manual SQL.
 */
@Entity
@Table(name = "payteller_webhook_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PayTellerWebhookEvent {

    @Id
    @Column(name = "event_id", length = 128, nullable = false, updatable = false)
    private String eventId;

    @Column(name = "event_type", length = 128)
    private String eventType;

    @Column(name = "reference", length = 64)
    private String reference;

    @Column(name = "received_at", nullable = false, updatable = false)
    private Instant receivedAt;
}
