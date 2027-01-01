package com.speedbet.api.payment.payteller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.PayTellerSettingsService;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * PayTeller direct MoMo endpoints (Ghana MoMo). No hosted page and
 * no redirect: the quote is shown on our deposit page, the prompt
 * lands on the customer's phone after they confirm the total, and
 * confirmation happens in the background. No gateway name is shown
 * user-side; the private direct URLs never leave the backend.
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/payteller {amount, phone, network?}
 *        -> {reference, status, state:"quoted",
 *            nextAction:"confirm_direct",
 *            quote:{principal, providerFee, total, currency:"GHS"}}
 *           (unknownOutcome:true when the create outcome is unknown
 *           — poll status, never re-charge)
 *   POST /api/wallet/deposit/payteller/confirm {reference}
 *        -> status view; submits the prompt exactly once, repeat
 *           calls poll only
 *   POST /api/wallet/deposit/payteller/code {reference, code}
 *        -> status view (only when codeRequired was true)
 *   POST /api/wallet/deposit/payteller/cancel {reference}
 *        -> status view; cancels a still-quoted deposit only
 *   GET  /api/wallet/deposit/payteller/{reference}/status
 *        -> {reference, status, state, credited, amount, quote,
 *            nextAction, codeRequired, failureMessage} (owner-only;
 *            re-queries the provider and credits exactly once on a
 *            verified successful)
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is
 * the X-Payteller-Signature HMAC-SHA256 over "{t}.{rawBody}" keyed
 * with the webhook signing secret, 5-minute window, verified before
 * any parsing is trusted; handling is idempotent on event.id and
 * credit still requires the authenticated re-verify):
 *   POST /api/webhooks/payteller
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PayTellerController {

    private final PayTellerService paytellerService;
    private final PayTellerSettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/payteller")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                paytellerService.initiateDeposit(user, request, req)));
    }

    @PostMapping("/api/wallet/deposit/payteller/confirm")
    public ResponseEntity<ApiResponse<Map<String, Object>>> confirm(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                paytellerService.confirmDeposit(user, req)));
    }

    @PostMapping("/api/wallet/deposit/payteller/code")
    public ResponseEntity<ApiResponse<Map<String, Object>>> code(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                paytellerService.submitCode(user, req)));
    }

    @PostMapping("/api/wallet/deposit/payteller/cancel")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                paytellerService.cancelDeposit(user, req)));
    }

    @GetMapping({"/api/wallet/deposit/payteller/{reference}/status",
            "/api/wallet/deposit/payteller/status/{reference}"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                paytellerService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/payteller")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-Payteller-Signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("payteller webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        PayTellerSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String secret = cfg == null ? null : cfg.webhookSecret();
        if (secret == null || secret.isBlank()) {
            // Fail closed: without the signing secret nothing can be
            // trusted. 503 so the provider retries once it is saved.
            log.warn("payteller webhook: webhook secret not configured — "
                    + "save it in the super admin panel");
            return ResponseEntity.status(503).body("Webhook not configured");
        }
        if (!PayTellerSupport.verifySignature(secret, signature, rawBody)) {
            log.warn("payteller webhook: invalid signature — "
                    + "check the webhook secret saved in the super admin panel");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        Map<String, Object> event;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(
                    new String(rawBody, StandardCharsets.UTF_8), Map.class);
            event = parsed;
        } catch (Exception e) {
            log.warn("payteller webhook: invalid payload");
            return ResponseEntity.status(400).body("Invalid payload");
        }
        if (event == null || event.get("id") == null
                || event.get("id").toString().isBlank()) {
            return ResponseEntity.status(400).body("Missing event id");
        }

        try {
            paytellerService.handleWebhook(event);
        } catch (Exception e) {
            // Verified signature but handling/verify failed (e.g.
            // provider unreachable, re-verify not successful yet):
            // 500 so the provider retries — credit is idempotent on
            // replay and the event is recorded only after handling.
            log.error("payteller webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
