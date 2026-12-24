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
import java.util.UUID;

/**
 * One One Wallet deposit attempt (MSport Ghana MoMo / Nigeria
 * bank+card). Written BEFORE the payment-intent create call so the
 * webhook / status poll always has a durable record to settle
 * against, even if the create response is lost (timeout) or the
 * process restarts while the customer approves the prompt. The exact
 * create body and its Idempotency-Key are stored so a lost create can
 * be replayed verbatim (same key + same body returns the stored
 * response provider-side — never a second charge). Rows are kept
 * after settlement. New table arrives via Hibernate ddl-auto=update —
 * no manual SQL.
 *
 * Amounts are integer minor units (pesewas/kobo), exactly as the
 * One Wallet API speaks: requestedMinor is what the customer asked to
 * deposit (the amount sent on create), merchantAmountMinor is the
 * exact credit confirmed on re-query (requested minus any excess-fee
 * deduction), feeMinor is charged to the customer ON TOP, and
 * totalMinor is what the customer actually pays.
 *
 * Exactly-once credit does not rely on this row alone: WalletService
 * dedupes on providerRef = reference (409 on replay), and
 * {@code credited} records that the credit landed.
 */
@Entity
@Table(name = "onewallet_deposits")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class OneWalletDeposit {

    /** Our reference — primary key, sent to One Wallet and echoed on re-query/webhook. */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** One Wallet payment intent id (pi_...). Null until create answers (or is replayed). */
    @Column(name = "intent_id", length = 128)
    private String intentId;

    /** Idempotency-Key used on create; reused ONLY to replay that same create. */
    @Column(name = "idempotency_key", length = 64, nullable = false)
    private String idempotencyKey;

    /** Exact JSON body sent on create, for verbatim idempotent replay. No secrets in it. */
    @Column(name = "create_body", columnDefinition = "TEXT")
    private String createBody;

    /** GHS or NGN. */
    @Column(name = "currency", length = 8, nullable = false)
    private String currency;

    /** mobile_money | bank_transfer | card. */
    @Column(name = "method", length = 32, nullable = false)
    private String method;

    /** MTN | TELECEL | AIRTELTIGO for Ghana MoMo, else null. */
    @Column(name = "network", length = 32)
    private String network;

    @Column(name = "phone", length = 32)
    private String phone;

    /** Requested amount in minor units — what the customer asked to deposit. */
    @Column(name = "requested_minor", nullable = false)
    private long requestedMinor;

    /** Exact credit in minor units once confirmed (merchant_amount on re-query). */
    @Column(name = "merchant_amount_minor")
    private Long merchantAmountMinor;

    /** Customer fee on top, minor units (fee_charged_to_customer). */
    @Column(name = "fee_minor")
    private Long feeMinor;

    /** Total the customer pays, minor units (amount on the intent). */
    @Column(name = "total_minor")
    private Long totalMinor;

    /**
     * Contract status: pending | succeeded | failed | unknown |
     * manual_review. "failed" is terminal provider-side; a late
     * verified success against it is parked by One Wallet for review
     * and never silently credited here either.
     */
    @Column(name = "status", length = 32, nullable = false)
    private String status;

    /** Provider status verbatim (requires_action, processing, succeeded, ...), for audit. */
    @Column(name = "provider_status", length = 64)
    private String providerStatus;

    /** next_action.type last seen (await_prompt, submit_otp, embedded, ...). */
    @Column(name = "next_action_type", length = 64)
    private String nextActionType;

    @Column(name = "checkout_url", columnDefinition = "TEXT")
    private String checkoutUrl;

    @Column(name = "failure_code", length = 128)
    private String failureCode;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    /** True once WalletService.credit has landed for this reference. */
    @Column(name = "credited", nullable = false)
    private boolean credited;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
