package com.speedbet.api.payment.paygate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One PayGate hosted-checkout deposit this service created.
 *
 * The row is written BEFORE the checkout URL is returned to the
 * player, so settlement always has something durable to match against:
 * PayGate documents no status/verify endpoint and no webhook payload
 * shape, so this row — not a provider read — is the record of what was
 * asked for, what the customer was charged, and whether it settled.
 *
 * Unlike the AkwaPay pending ledger, settled rows are KEPT: the
 * return page polls the status endpoint after the redirect, the
 * webhook dedupes on the PayGate id, and the super-admin safety net
 * lists what is still open. Status moves PENDING → SUCCEEDED or
 * PENDING → FAILED; SUCCEEDED is terminal, and a FAILED row can still
 * be confirmed by the super admin (or a late success webhook) after
 * checking the PayGate dashboard by eye. Crediting itself dedupes in
 * WalletService.credit() on {@link #reference}, so no path can credit
 * twice.
 */
@Entity
@Table(name = "paygate_pending_intents")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PayGatePendingIntent {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";

    /**
     * Our own reference — the primary key, and the string
     * WalletService dedupes the credit on. It also rides in the
     * redirect_url so the return page can poll the status endpoint.
     * Format: pgdep-<32-hex userId>-<16-hex nonce>.
     */
    @Id
    @Column(name = "reference", length = 64, nullable = false, updatable = false)
    private String reference;

    /**
     * PayGate's payment id (api-...). Null only in the brief window
     * between writing this row and PayGate answering the create — the
     * webhook matches on this id.
     */
    @Column(name = "paygate_id", length = 128)
    private String paygateId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** GHS the player asked to deposit — this is what the wallet is credited on success. */
    @Column(name = "requested_amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal requestedAmountGhs;

    /**
     * GHS the customer is charged at checkout: requested + 2.5%
     * customer fee, the same basis as the ShinobiPay MoMo flow. The
     * webhook amount is cross-checked against this figure.
     */
    @Column(name = "total_amount_ghs", nullable = false, precision = 19, scale = 2)
    private BigDecimal totalAmountGhs;

    /** PENDING / SUCCEEDED / FAILED. */
    @Column(name = "status", length = 16, nullable = false)
    private String status;

    /** The hosted checkout URL PayGate returned, kept for the admin safety net. */
    @Column(name = "checkout_url", columnDefinition = "TEXT")
    private String checkoutUrl;

    /** How the row settled (webhook / admin confirm / create failed / ...), for the audit trail. */
    @Column(name = "settlement_note", columnDefinition = "TEXT")
    private String settlementNote;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "settled_at")
    private Instant settledAt;
}
