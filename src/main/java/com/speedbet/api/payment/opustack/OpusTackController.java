package com.speedbet.api.payment.opustack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.OpusTackSettingsService;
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
 * OpusTack Pay direct MoMo push endpoints (CrownBet Ghana MoMo).
 * No hosted page and no redirect: the prompt lands on the customer's
 * phone and confirmation happens in the background.
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/opustack {amount, phone, network?}
 *        -> {reference, status, nextAction} where nextAction is
 *           approve_prompt | submit_otp (unknownOutcome:true when the
 *           charge outcome is unknown — poll status, never re-charge)
 *   POST /api/wallet/deposit/opustack/otp {reference, otp}
 *        -> {reference, status, nextAction}
 *   GET  /api/wallet/deposit/opustack/status/{reference}
 *        -> {reference, status, credited, amount, failureMessage}
 *           (owner-only; verifies with OpusTack and credits exactly
 *           once on a verified success)
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is
 * the x-opustack-signature HMAC-SHA512 over the raw body, verified
 * before any parsing is trusted, and credit still requires an API
 * verify):
 *   POST /api/webhooks/opustack
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class OpusTackController {

    private final OpusTackService opustackService;
    private final OpusTackSettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/opustack")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                opustackService.initiateDeposit(user, request, req)));
    }

    @PostMapping("/api/wallet/deposit/opustack/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitOtp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                opustackService.submitOtp(user, req)));
    }

    @GetMapping("/api/wallet/deposit/opustack/status/{reference}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                opustackService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/opustack")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "x-opustack-signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("opustack webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String secret = cfg == null ? null : cfg.secretKey();
        if (!OpusTackSupport.verifySignature(secret, signature, rawBody)) {
            log.warn("opustack webhook: invalid signature — "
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
            opustackService.handleWebhook(event);
        } catch (Exception e) {
            // Verified signature but handling/verify failed (e.g.
            // OpusTack verify unreachable): 500 so OpusTack retries —
            // credit is idempotent on replay.
            log.error("opustack webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
