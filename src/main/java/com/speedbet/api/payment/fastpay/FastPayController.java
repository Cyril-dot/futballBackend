package com.speedbet.api.payment.fastpay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.FastPaySettingsService;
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
 * FastPay direct MoMo push endpoints (CrownBet Ghana MoMo).
 * No hosted page and no redirect: the prompt lands on the customer's
 * phone and confirmation happens in the background.
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/fastpay {amount, phone, network?}
 *        -> {reference, status, nextAction:"approve_prompt"}
 *           (unknownOutcome:true when the charge outcome is unknown —
 *           poll status, never re-charge)
 *   GET  /api/wallet/deposit/fastpay/{reference}/status
 *        -> {reference, status, credited, amount, failureMessage}
 *           (owner-only; verifies with FastPay and credits exactly
 *           once on a verified SUCCESS)
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is
 * the x-fastpay-signature HMAC-SHA256 hex over the raw body, keyed
 * with the webhook signing secret, verified before any parsing is
 * trusted, and credit still requires an API verify):
 *   POST /api/webhooks/fastpay
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class FastPayController {

    private final FastPayService fastpayService;
    private final FastPaySettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/fastpay")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                fastpayService.initiateDeposit(user, request, req)));
    }

    @GetMapping({"/api/wallet/deposit/fastpay/{reference}/status",
            "/api/wallet/deposit/fastpay/status/{reference}"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                fastpayService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/fastpay")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "x-fastpay-signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("fastpay webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        FastPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String secret = cfg == null ? null : cfg.webhookSecret();
        if (!FastPaySupport.verifySignature(secret, signature, rawBody)) {
            log.warn("fastpay webhook: invalid signature — "
                    + "check the secret saved in the super admin panel");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> event = objectMapper.readValue(
                    new String(rawBody, StandardCharsets.UTF_8), Map.class);
            if (event == null) {
                return ResponseEntity.status(400).body("Missing event");
            }
            fastpayService.handleWebhook(event);
        } catch (Exception e) {
            // Verified signature but handling/verify failed (e.g.
            // FastPay verify unreachable): 500 so FastPay retries —
            // credit is idempotent on replay.
            log.error("fastpay webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
