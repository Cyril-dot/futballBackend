package com.speedbet.api.payment.paymulti;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One PayMultiGateway deposit attempt (CrownBet Ghana MoMo). Written
 * BEFORE the provider call so the signed webhook / status poll always has
 * a durable record to settle against, even if the create response is lost
 * or the process restarts mid-prompt. Rows are kept after settlement
 * (unlike the AkwaPay pending-intent queue): PayMulti can send a late
 * payment.succeeded after a payment.failed, and the row is what that late
 * confirmation credits against. New table arrives via Hibernate
 * ddl-auto=update — no manual SQL.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and {@code credited}
 * records that the credit landed.
 */
@Entity
@Table(name = "paymulti_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PayMultiDeposit {

    /** Our reference — primary key, sent to PayMulti and echoed on webhooks. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    /** PayMulti payment id (for GET /payments/:id and OTP). Null until the create call returns. */
    @Column(name = "payment_id", length = 128)
    private String paymentId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Full GHS amount the customer deposits — credited in full (the 13% fee is merchant-side). */
    @Column(name = "amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountGhs;

    /** Same amount in integer pesewas, as sent to / expected back from PayMulti. */
    @Column(name = "amount_pesewas", nullable = false)
    private long amountPesewas;

    /** Normalised PayMulti network: mtn | telecel | airteltigo | gmoney. */
    @Column(name = "network", length = 32)
    private String network;

    /** Normalised E.164 Ghana phone the prompt was sent to. */
    @Column(name = "phone", length = 32)
    private String phone;

    /**
     * Contract status: pending | processing | succeeded | failed.
     * "failed" is NOT terminal for credit — a late payment.succeeded
     * still credits and flips this to succeeded.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (requires_payment_method, reversed, ...), for audit. */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

    @Column(name = "failure_code", length = 128)
    private String failureCode;

    @Column(name = "failure_message", columnDefinition = "TEXT")
    private String failureMessage;

    /** True once WalletService.credit has landed for this reference. */
    @Column(name = "credited", nullable = false)
    private boolean credited;

    /** Last webhook event id handled for this deposit (redelivery dedupe). */
    @Column(name = "last_event_id", length = 128)
    private String lastEventId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
