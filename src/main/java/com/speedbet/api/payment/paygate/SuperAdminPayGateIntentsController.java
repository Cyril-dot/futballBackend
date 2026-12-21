package com.speedbet.api.payment.paygate;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Super-admin safety net for PayGate deposits (secured by the
 * /api/super-admin/** rule). PayGate's webhook shape is undocumented
 * until a live payment proves it, so a deposit can land in the
 * provider dashboard without our webhook matching it. This is how it
 * gets settled: check the PayGate dashboard by eye, then confirm
 * (credit once, same idempotency as the webhook) or fail it here.
 *
 * GET  /api/super-admin/paygate/intents — open deposits (PENDING and
 *      FAILED), newest first.
 * POST /api/super-admin/paygate/intents/{reference}/confirm — credit
 *      the requested amount once and mark SUCCEEDED. Idempotent:
 *      confirming an already-settled deposit changes nothing.
 * POST /api/super-admin/paygate/intents/{reference}/fail — mark a
 *      pending deposit FAILED. A settled deposit cannot be failed.
 */
@Slf4j
@RestController
@RequestMapping("/api/super-admin/paygate/intents")
@RequiredArgsConstructor
public class SuperAdminPayGateIntentsController {

    private final PayGatePendingIntentRepository intents;
    private final PayGateSettlementService settlement;
    private final UserRepository users;

    public record IntentView(
            String reference,
            String paygateId,
            UUID userId,
            String userEmail,
            BigDecimal amount,
            BigDecimal totalAmount,
            String status,
            String checkoutUrl,
            String settlementNote,
            Instant createdAt,
            Instant settledAt) {
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<IntentView>>> openIntents() {
        List<IntentView> views = intents
                .findTop100ByStatusInOrderByCreatedAtDesc(List.of(
                        PayGatePendingIntent.STATUS_PENDING,
                        PayGatePendingIntent.STATUS_FAILED))
                .stream()
                .map(this::view)
                .toList();
        return ResponseEntity.ok(ApiResponse.ok(views));
    }

    @PostMapping("/{reference}/confirm")
    public ResponseEntity<ApiResponse<IntentView>> confirm(@PathVariable String reference) {
        PayGatePendingIntent intent = requireIntent(reference);
        PayGatePendingIntent settled = settlement.settleSuccess(intent, "admin confirm");
        log.info("paygate admin confirm: ref='{}' status={}", reference, settled.getStatus());
        return ResponseEntity.ok(ApiResponse.ok(view(settled), "Deposit confirmed and credited."));
    }

    @PostMapping("/{reference}/fail")
    public ResponseEntity<ApiResponse<IntentView>> fail(@PathVariable String reference) {
        PayGatePendingIntent intent = requireIntent(reference);
        if (PayGatePendingIntent.STATUS_SUCCEEDED.equals(intent.getStatus())) {
            throw ApiException.conflict("This deposit already settled — it cannot be marked failed.");
        }
        PayGatePendingIntent settled = settlement.settleFailure(intent, "admin fail");
        log.info("paygate admin fail: ref='{}' status={}", reference, settled.getStatus());
        return ResponseEntity.ok(ApiResponse.ok(view(settled), "Deposit marked failed."));
    }

    private PayGatePendingIntent requireIntent(String reference) {
        return intents.findById(reference)
                .orElseThrow(() -> ApiException.notFound("No PayGate deposit with that reference."));
    }

    private IntentView view(PayGatePendingIntent intent) {
        String email = users.findById(intent.getUserId())
                .map(user -> user.getEmail())
                .orElse(null);
        return new IntentView(
                intent.getReference(),
                intent.getPaygateId(),
                intent.getUserId(),
                email,
                intent.getRequestedAmountGhs(),
                intent.getTotalAmountGhs(),
                intent.getStatus(),
                intent.getCheckoutUrl(),
                intent.getSettlementNote(),
                intent.getCreatedAt(),
                intent.getSettledAt());
    }
}
