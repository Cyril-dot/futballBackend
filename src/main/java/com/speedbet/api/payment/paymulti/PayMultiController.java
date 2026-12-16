package com.speedbet.api.payment.paymulti;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.PayMultiSettingsService;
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
import java.time.Instant;
import java.util.Map;

/**
 * PayMultiGateway endpoints (CrownBet Ghana MoMo).
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/paymulti {amount, network, phone}
 *        → {reference, paymentId, status, nextAction}
 *   POST /api/wallet/deposit/paymulti/{reference}/otp {otp} | {resend:true}
 *        → {reference, paymentId, status, nextAction}
 *   GET  /api/wallet/deposit/paymulti/{reference}/status
 *        → {reference, status, failureCode?, failureMessage?}
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is the
 * PayMulti-Signature HMAC over the raw body, verified before any parsing
 * is trusted):
 *   POST /api/webhooks/paymulti
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PayMultiController {

    private final PayMultiService payMultiService;
    private final PayMultiSettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/paymulti")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                payMultiService.initiateDeposit(user, request, req)));
    }

    @PostMapping("/api/wallet/deposit/paymulti/{reference}/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @PathVariable String reference,
            @RequestBody(required = false) Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                payMultiService.submitOtp(user, reference, req)));
    }

    @GetMapping("/api/wallet/deposit/paymulti/{reference}/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                payMultiService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/paymulti")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "PayMulti-Signature", required = false) String signature,
            @RequestHeader(value = "PayMulti-Event-Id", required = false) String eventIdHeader,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("paymulti webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        PayMultiSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String webhookSecret = cfg == null ? null : cfg.webhookSecret();
        if (!PayMultiSupport.verifySignature(webhookSecret, signature, rawBody,
                Instant.now().getEpochSecond())) {
            log.warn("paymulti webhook: invalid signature, event='{}' — "
                    + "check the webhook secret saved in the super admin panel", eventIdHeader);
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> event = objectMapper.readValue(
                    new String(rawBody, StandardCharsets.UTF_8), Map.class);
            if (event == null) {
                return ResponseEntity.status(400).body("Missing event");
            }
            String eventId = eventIdHeader != null && !eventIdHeader.isBlank()
                    ? eventIdHeader.trim()
                    : (event.get("id") == null ? null : event.get("id").toString());
            log.info("paymulti webhook: event='{}' type='{}'", eventId, event.get("type"));
            payMultiService.handleWebhookEvent(eventId, event);
        } catch (Exception e) {
            // Verified signature but handling failed (e.g. DB down):
            // 500 so PayMulti retries — credit is idempotent on replay.
            log.error("paymulti webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
