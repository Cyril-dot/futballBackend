package com.speedbet.api.payment.fastpay;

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
 * One FastPay direct MoMo push deposit attempt (CrownBet Ghana).
 * Written BEFORE the charge call so the signed webhook / status poll
 * always has a durable record to settle against, even if the charge
 * response is lost (timeout) or the process restarts while the
 * customer is approving the prompt. Rows are kept
 * after settlement: a late success after a failed verify still credits
 * against this row. New table arrives via Hibernate ddl-auto=update —
 * no manual SQL.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and
 * {@code credited} records that the credit landed.
 */
@Entity
@Table(name = "fastpay_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class FastPayDeposit {

    /** Our reference (cbfp-...) — primary key, sent to FastPay and echoed on verify/webhook. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Full GHS amount the customer deposits — credited in full, no fee on top. */
    @Column(name = "amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountGhs;

    /** Provider fee (decimal GHS) from verify — audit only, gross is credited. */
    @Column(name = "fee_ghs", precision = 19, scale = 2)
    private BigDecimal feeGhs;

    /** Provider net_amount (decimal GHS) from verify — audit only. */
    @Column(name = "net_amount_ghs", precision = 19, scale = 2)
    private BigDecimal netAmountGhs;

    /** Normalised E.164 Ghana phone the MoMo prompt was sent to. */
    @Column(name = "phone", length = 32)
    private String phone;

    /** Provider network: MTN | TELECEL | AT. */
    @Column(name = "network", length = 16)
    private String network;

    /** Email sent on the charge (account email or synthetic crownbet.local). */
    @Column(name = "email", length = 255)
    private String email;

    /**
     * Contract status: pending | success | failed. "failed" is NOT
     * terminal for credit — a late verified success still credits and
     * flips this to success.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (PENDING, SUCCESS, FAILED), for audit. */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

    /** Contract next action while pending: approve_prompt. */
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
