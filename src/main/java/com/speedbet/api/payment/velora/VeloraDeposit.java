package com.speedbet.api.payment.velora;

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
 * One Velora hosted-checkout deposit attempt (CrownBet Ghana MoMo).
 * Written BEFORE the initialize call so the signed callback / status
 * poll always has a durable record to settle against, even if the
 * initialize response is lost (timeout) or the process restarts while
 * the customer is on Velora's OTP page. Rows are kept after settlement:
 * a late success after a failed verify still credits against this row.
 * New table arrives via Hibernate ddl-auto=update — no manual SQL.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and {@code credited}
 * records that the credit landed.
 */
@Entity
@Table(name = "velora_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class VeloraDeposit {

    /** Our reference — primary key, sent to Velora and echoed on verify/callback. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Full GHS amount the customer deposits — credited in full, no fee on top. */
    @Column(name = "amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountGhs;

    /** Normalised E.164 Ghana phone the OTP checkout was opened for. */
    @Column(name = "phone", length = 32)
    private String phone;

    @Column(name = "customer_name", length = 128)
    private String customerName;

    /** Hosted checkout URL returned by initialize. Null when the response was lost. */
    @Column(name = "checkout_url", columnDefinition = "TEXT")
    private String checkoutUrl;

    /**
     * Contract status: pending | success | failed. "failed" is NOT
     * terminal for credit — a late verified success still credits and
     * flips this to success.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (otp_required, success, ...), for audit. */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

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
