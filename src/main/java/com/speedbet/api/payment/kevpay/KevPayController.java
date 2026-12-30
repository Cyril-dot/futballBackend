package com.speedbet.api.payment.kevpay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.KevPaySettingsService;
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
 * kevPay direct MoMo push endpoints (Ghana MoMo).
 * No hosted page and no redirect: the prompt lands on the customer's
 * phone and confirmation happens in the background. No gateway name
 * is shown user-side.
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/kevpay {amount, phone, network?}
 *        -> {reference, status, nextAction:"approve_prompt"|"submit_otp"}
 *           (unknownOutcome:true when the outcome is unknown — poll
 *           status, never re-charge)
 *   POST /api/wallet/deposit/kevpay/otp {reference, otp}
 *        -> same view (only when nextAction was submit_otp)
 *   GET  /api/wallet/deposit/kevpay/{reference}/status
 *        -> {reference, status, credited, amount, failureMessage,
 *            nextAction} (owner-only; re-queries kevPay and credits
 *            exactly once on a verified succeeded)
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is
 * the X-KevPay-Signature HMAC-SHA256 over "{t}.{rawBody}" keyed with
 * the whsec_ signing secret, 5-minute window, verified before any
 * parsing is trusted; handling is idempotent on event.id and credit
 * still requires the exact-amount check):
 *   POST /api/webhooks/kevpay
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class KevPayController {

    private final KevPayService kevpayService;
    private final KevPaySettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/kevpay")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                kevpayService.initiateDeposit(user, request, req)));
    }

    @PostMapping("/api/wallet/deposit/kevpay/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                kevpayService.submitOtp(user, req)));
    }

    @GetMapping({"/api/wallet/deposit/kevpay/{reference}/status",
            "/api/wallet/deposit/kevpay/status/{reference}"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                kevpayService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/kevpay")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-KevPay-Signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("kevpay webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String secret = cfg == null ? null : cfg.webhookSecret();
        if (!KevPaySupport.verifySignature(secret, signature, rawBody)) {
            log.warn("kevpay webhook: invalid signature — "
                    + "check the webhook secret saved in the super admin panel");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> event = objectMapper.readValue(
                    new String(rawBody, StandardCharsets.UTF_8), Map.class);
            if (event == null) {
                return ResponseEntity.status(400).body("Missing event");
            }
            kevpayService.handleWebhook(event);
        } catch (Exception e) {
            // Verified signature but handling/verify failed (e.g.
            // kevPay unreachable): 500 so kevPay retries — credit is
            // idempotent on replay.
            log.error("kevpay webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
