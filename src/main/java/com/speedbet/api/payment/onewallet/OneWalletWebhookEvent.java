package com.speedbet.api.payment.onewallet;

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
 * One processed One Wallet webhook delivery, keyed by the event id
 * (evt_...) — the dedupe record. Written only AFTER the event has
 * been handled (re-query + credit), so a handler failure returns 500,
 * writes nothing, and One Wallet's retry is processed for real; a
 * redelivery of an already-processed event reads this row and
 * answers 200 without doing anything. New table arrives via
 * Hibernate ddl-auto=update — no manual SQL.
 */
@Entity
@Table(name = "onewallet_webhook_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class OneWalletWebhookEvent {

    @Id
    @Column(name = "event_id", length = 128, nullable = false, updatable = false)
    private String eventId;

    @Column(name = "event_type", length = 128)
    private String eventType;

    @Column(name = "reference", length = 64)
    private String reference;

    @Column(name = "processed_at", nullable = false, updatable = false)
    private Instant processedAt;
}
