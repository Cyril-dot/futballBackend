package com.speedbet.api.payment.onewallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/**
 * One Wallet deposit endpoints (MSport Ghana MoMo / Nigeria bank+card).
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig;
 * MSport-client scope, selected-gateway, key and pause gates are
 * enforced in the service). The shared frontend contract paths and
 * this backend's /api/wallet/deposit/** convention are both served:
 *   POST /api/deposits/onewallet/init          {amount, phone, network, currency, method}
 *   POST /api/wallet/deposit/onewallet/init    (same)
 *        -> {reference, intentId, status, nextActionType, clientSecret,
 *            checkoutUrl, amountMinor (total incl. fee on top),
 *            merchantAmountMinor, feeMinor, currency, expiresAt,
 *            ussdFallback, autoPrompt, promptSent, nextAction, ...}
 *   GET  /api/deposits/onewallet/status?reference=
 *   GET  /api/wallet/deposit/onewallet/status?reference=   (same)
 *        -> {reference, status, credited, amountMinor,
 *            merchantAmountMinor, failureCode, failureReason, ...}
 *            (owner-only; re-queries One Wallet and credits the
 *            confirmed merchant_amount exactly once on succeeded)
 *   POST /api/deposits/onewallet/otp           {reference, otp}
 *   POST /api/wallet/deposit/onewallet/otp     (same)
 *   POST /api/deposits/onewallet/verify-number {phone, network, amount}
 *   POST /api/wallet/deposit/onewallet/verify-number       (same)
 *        -> provider body verbatim (verified, account_name, can_prompt, amount)
 *
 * Webhook (public — POST /api/webhooks/** is permitAll; identity is
 * the Ed25519 signature over the raw body, verified before any
 * parsing is trusted, and credit still requires a re-query):
 *   POST /api/webhooks/onewallet
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class OneWalletController {

    private final OneWalletService oneWalletService;
    private final OneWalletClient client;
    private final ObjectMapper objectMapper;

    @PostMapping({"/api/deposits/onewallet/init", "/api/wallet/deposit/onewallet/init"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> init(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                oneWalletService.initiateDeposit(user, request, req)));
    }

    @GetMapping({"/api/deposits/onewallet/status", "/api/wallet/deposit/onewallet/status"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @RequestParam String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                oneWalletService.status(user, reference)));
    }

    @PostMapping({"/api/deposits/onewallet/otp", "/api/wallet/deposit/onewallet/otp"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> otp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                oneWalletService.submitOtp(user, req)));
    }

    @PostMapping({"/api/deposits/onewallet/verify-number",
            "/api/wallet/deposit/onewallet/verify-number"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> verifyNumber(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                oneWalletService.verifyNumber(user, request, req)));
    }

    /**
     * Signed webhook delivery. Verify in guide order: raw body bytes,
     * 300-second timestamp window, kid lookup (refetch once on unknown
     * kid), Ed25519 over "&lt;timestamp&gt;.&lt;eventId&gt;.&lt;rawBody&gt;",
     * then dedupe + re-query in the service. 200 fast once handled;
     * 400 for a bad/stale signature; 500 only when handling could not
     * complete so One Wallet retries (credit is idempotent on replay).
     */
    @PostMapping("/api/webhooks/onewallet")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "x-onewallet-event-id", required = false) String eventId,
            @RequestHeader(value = "x-onewallet-timestamp", required = false) String timestamp,
            @RequestHeader(value = "x-onewallet-signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("onewallet webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (eventId == null || timestamp == null || signature == null) {
            log.warn("onewallet webhook: missing signature headers — rejected");
            return ResponseEntity.status(400).body("Missing signature headers");
        }
        long signedAt;
        try {
            signedAt = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            return ResponseEntity.status(400).body("Bad timestamp");
        }
        if (!OneWalletSupport.timestampFresh(signedAt, Instant.now().getEpochSecond())) {
            log.warn("onewallet webhook: stale timestamp — rejected");
            return ResponseEntity.status(400).body("Stale timestamp");
        }
        OneWalletSupport.SignatureParts parts =
                OneWalletSupport.parseSignatureHeader(signature);
        if (parts == null) {
            return ResponseEntity.status(400).body("Bad signature header");
        }
        String publicKeyPem = client.webhookPublicKey(parts.kid());
        if (publicKeyPem == null) {
            log.warn("onewallet webhook: unknown kid — rejected");
            return ResponseEntity.status(400).body("Unknown key");
        }
        if (!OneWalletSupport.verifyWebhookSignature(
                publicKeyPem, timestamp.trim(), eventId, rawBody, parts.v1())) {
            log.warn("onewallet webhook: invalid signature — rejected");
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> event = objectMapper.readValue(
                    new String(rawBody, StandardCharsets.UTF_8), Map.class);
            if (event == null) {
                return ResponseEntity.status(400).body("Missing event");
            }
            oneWalletService.handleWebhook(event);
        } catch (Exception e) {
            log.error("onewallet webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }
}
