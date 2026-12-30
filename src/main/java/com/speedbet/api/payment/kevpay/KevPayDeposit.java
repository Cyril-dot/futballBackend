package com.speedbet.api.payment.kevpay;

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
 * One kevPay direct MoMo push deposit attempt (Ghana GHS).
 * Written BEFORE the intent call so the signed webhook / status poll
 * always has a durable record to settle against, even if a response
 * is lost (timeout) or the process restarts while the customer is
 * approving the prompt. Rows are kept after settlement: a late
 * success after a failed read still credits against this row. New
 * table arrives via Hibernate ddl-auto=update — no manual SQL.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and
 * {@code credited} records that the credit landed.
 */
@Entity
@Table(name = "kevpay_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class KevPayDeposit {

    /** Our reference (cbkp-...) — primary key, sent to kevPay as the intent reference. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Full GHS amount the customer deposits — credited in full, no fee on top. */
    @Column(name = "amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountGhs;

    /** kevPay intent id (pi_...) once the intent is created. */
    @Column(name = "intent_id", length = 128)
    private String intentId;

    /** AES-256-GCM encrypted intent client secret — server-side only, never returned. */
    @Column(name = "client_secret_encrypted", columnDefinition = "TEXT")
    private String clientSecretEncrypted;

    /** Customer fee in GHS (audit only — the full requested amount is credited). */
    @Column(name = "fee_ghs", precision = 19, scale = 2)
    private BigDecimal feeGhs;

    /** Total charged to the customer in GHS (audit only). */
    @Column(name = "charged_ghs", precision = 19, scale = 2)
    private BigDecimal chargedGhs;

    /** Local Ghana phone (0XXXXXXXXX) the MoMo prompt was sent to. */
    @Column(name = "phone", length = 32)
    private String phone;

    /** kevPay network: MTN | Telecel | AirtelTigo. */
    @Column(name = "network", length = 32)
    private String network;

    /**
     * Contract status: pending | success | failed. "failed" is NOT
     * terminal for credit — a late verified success still credits and
     * flips this to success. Provider processing/unknown stay pending.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (created, processing, unknown, succeeded, failed). */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

    /** Contract next action while pending: approve_prompt | submit_otp. */
    @Column(name = "next_action", length = 32)
    private String nextAction;

    @Column(name = "failure_code", length = 128)
    private String failureCode;

    @Column(name = "failure_message", columnDefinition = "TEXT")
    private String failureMessage;

    /** True once WalletService.credit has landed for this reference. */
    @Column(name = "credited", nullable = false)
    private boolean credited;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
