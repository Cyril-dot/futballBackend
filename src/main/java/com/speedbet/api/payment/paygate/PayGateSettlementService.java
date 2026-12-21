package com.speedbet.api.payment.paygate;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Settles PayGate intents exactly once, whichever path proves the
 * payment first: the webhook, or the super admin confirming by eye
 * from the PayGate dashboard (the safety net while the webhook shape
 * is unproven). Both paths land here so the crediting rule can never
 * drift between them.
 *
 * The wallet is credited the REQUESTED amount recorded at creation —
 * never a figure read back from the provider. WalletService.credit()
 * dedupes on the reference (409 on a second attempt), and the intent
 * status is the second guard: SUCCEEDED is terminal, so a redelivered
 * webhook or a double-tapped admin confirm is a no-op.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayGateSettlementService {

    private final WalletService walletService;
    private final ReferralService referralService;
    private final PayGatePendingIntentRepository intents;

    /**
     * Credits the wallet for a proven payment and marks the intent
     * SUCCEEDED. Already-SUCCEEDED is a no-op. A FAILED intent can
     * still succeed here (late success webhook, or the admin verified
     * the payment in the dashboard after a failure shape arrived).
     * Referral commission is attributed on the same successful credit,
     * matching the AkwaPay deposit handler; commission failure is
     * caught and logged but never rolls back the deposit.
     */
    public PayGatePendingIntent settleSuccess(PayGatePendingIntent intent, String source) {
        if (PayGatePendingIntent.STATUS_SUCCEEDED.equals(intent.getStatus())) {
            log.info("paygate settle: ref='{}' already SUCCEEDED — {} is a no-op",
                    intent.getReference(), source);
            return intent;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("provider", "paygate");
        metadata.put("reference", intent.getReference());
        if (intent.getPaygateId() != null) metadata.put("paygateId", intent.getPaygateId());

        try {
            walletService.credit(intent.getUserId(), intent.getRequestedAmountGhs(),
                    TxKind.DEPOSIT, intent.getReference(), metadata);
            log.info("paygate settle: GHS {} credited to userId='{}' ref='{}' via {}",
                    intent.getRequestedAmountGhs(), intent.getUserId(), intent.getReference(), source);
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Wallet already credited on an earlier attempt — attribute
            // now (idempotent per ref) so commission is not lost, then
            // fall through to marking the intent settled.
            log.warn("paygate settle: duplicate ref='{}' already credited — marking settled via {}",
                    intent.getReference(), source);
            try {
                referralService.attributeCommission(
                        intent.getUserId(), intent.getRequestedAmountGhs(), intent.getReference());
            } catch (Exception attributionEx) {
                log.error("paygate settle: commission attribution on duplicate failed for userId='{}' — investigate",
                        intent.getUserId(), attributionEx);
            }
            return markSettled(intent, PayGatePendingIntent.STATUS_SUCCEEDED, source);
        }

        try {
            referralService.attributeCommission(
                    intent.getUserId(), intent.getRequestedAmountGhs(), intent.getReference());
        } catch (Exception ex) {
            // Commission failure must NEVER roll back the deposit.
            log.error("paygate settle: commission attribution failed for userId='{}' — investigate",
                    intent.getUserId(), ex);
        }
        return markSettled(intent, PayGatePendingIntent.STATUS_SUCCEEDED, source);
    }

    /**
     * Marks a still-pending intent FAILED. A SUCCEEDED intent never
     * un-succeeds, and an already-FAILED one keeps its first note.
     */
    public PayGatePendingIntent settleFailure(PayGatePendingIntent intent, String source) {
        if (!PayGatePendingIntent.STATUS_PENDING.equals(intent.getStatus())) {
            log.info("paygate settle: ref='{}' is {} — failure via {} ignored",
                    intent.getReference(), intent.getStatus(), source);
            return intent;
        }
        return markSettled(intent, PayGatePendingIntent.STATUS_FAILED, source);
    }

    private PayGatePendingIntent markSettled(PayGatePendingIntent intent, String status, String source) {
        intent.setStatus(status);
        intent.setSettledAt(Instant.now());
        intent.setSettlementNote(source);
        PayGatePendingIntent saved = intents.save(intent);
        log.info("paygate settle: ref='{}' -> {} via {}", saved.getReference(), status, source);
        return saved;
    }
}
