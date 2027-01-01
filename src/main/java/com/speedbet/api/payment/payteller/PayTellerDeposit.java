package com.speedbet.api.payment.payteller;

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
 * One PayTeller direct MoMo deposit attempt (Ghana GHS). Written
 * BEFORE the create-payment call so the signed webhook / status poll
 * always has a durable record to settle against, even if a response
 * is lost (timeout) or the process restarts while the customer is
 * approving the prompt. Rows are kept after settlement: a late
 * verified success after a failed read still credits against this
 * row. New table arrives via Hibernate ddl-auto=update — no manual
 * SQL.
 *
 * The private direct status/pay/sms URLs are payment-specific
 * capabilities: each is stored AES-256-GCM encrypted
 * (PayTellerSettingsCrypto, keyed from the JWT secret), is only ever
 * called server-side, and is cleared on every terminal transition.
 * They are never returned to the browser and never logged.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and
 * {@code credited} records that the credit landed.
 */
@Entity
@Table(name = "payteller_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PayTellerDeposit {

    /** Our reference (cbpt-...) — primary key, sent to the provider as the payment reference. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** Full GHS amount the customer deposits — credited in full on verified success. */
    @Column(name = "amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountGhs;

    /** Provider payment id once the direct payment is created. */
    @Column(name = "provider_payment_id", length = 128)
    private String providerPaymentId;

    /** AES-256-GCM encrypted private direct status URL — server-side only, never returned. */
    @Column(name = "direct_status_url_encrypted", columnDefinition = "TEXT")
    private String directStatusUrlEncrypted;

    /** AES-256-GCM encrypted private direct pay URL — POSTed exactly once, on confirm. */
    @Column(name = "direct_pay_url_encrypted", columnDefinition = "TEXT")
    private String directPayUrlEncrypted;

    /** AES-256-GCM encrypted private direct sms URL — only for the code step. */
    @Column(name = "direct_sms_url_encrypted", columnDefinition = "TEXT")
    private String directSmsUrlEncrypted;

    /**
     * Direct-flow state: quoted | submitting | submitted |
     * code_required | completed | failed | cancelled. Null only
     * between the pre-create row write and the quote landing (or when
     * the create outcome is unknown). "quoted" means the customer has
     * been shown principal + fee + total and no prompt has been sent;
     * the atomic quoted -> submitting claim is the once-guard for the
     * pay POST.
     */
    @Column(name = "state", length = 32)
    private String state;

    /** Quote principal in GHS — validated exactly equal to amountGhs before quoting. */
    @Column(name = "quote_principal", precision = 19, scale = 2)
    private BigDecimal quotePrincipal;

    /** Quote provider fee in GHS, shown to the customer on top of the principal. */
    @Column(name = "quote_fee", precision = 19, scale = 2)
    private BigDecimal quoteFee;

    /** Quote total in GHS (principal + fee) — echoed in fee_authorization on confirm. */
    @Column(name = "quote_total", precision = 19, scale = 2)
    private BigDecimal quoteTotal;

    /** Quote policy as JSON text — echoed back verbatim in fee_authorization. */
    @Column(name = "quote_policy", columnDefinition = "TEXT")
    private String quotePolicy;

    /** Local Ghana phone (0XXXXXXXXX) the MoMo prompt is sent to. */
    @Column(name = "phone", length = 32)
    private String phone;

    /** Direct pay method: mtn | telecel | at. */
    @Column(name = "network", length = 32)
    private String network;

    /**
     * Contract status: pending | success | failed. "failed" is NOT
     * terminal for credit — a late verified success still credits and
     * flips this to success. Provider processing stays pending.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (pending, successful, success, failed, ...). */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

    @Column(name = "failure_code", length = 128)
    private String failureCode;

    /** User-safe failure wording (provider name scrubbed) — safe to return. */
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
