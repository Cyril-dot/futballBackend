package com.speedbet.api.payment.velora;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.superadmin.VeloraSettingsService;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Velora hosted OTP checkout endpoints (CrownBet Ghana MoMo).
 *
 * User (authenticated — anyRequest().authenticated() in SecurityConfig):
 *   POST /api/wallet/deposit/velora {amount, phone, name}
 *        → {reference, checkoutUrl, status} (unknownOutcome:true with a
 *          null checkoutUrl when the initialize outcome is unknown —
 *          poll the status endpoint, never re-initialize)
 *   GET  /api/wallet/deposit/velora/{reference}
 *        → {reference, status, credited, failureCode?, failureMessage?}
 *          (owner-only; verifies with Velora and credits exactly once
 *          on a verified success)
 *
 * Callback (public — POST /api/webhooks/** is permitAll; identity is
 * the X-AlphaPay-Signature HMAC over the raw body, verified before any
 * parsing is trusted, and credit still requires an API verify):
 *   POST /api/webhooks/velora
 *
 * Browser landing (public — explicit GET permitAll in SecurityConfig):
 *   GET  /api/webhooks/velora → 302 to the CrownBet wallet page.
 *   Velora redirects the customer's browser to the callback_url after
 *   the OTP step; users must never land on the backend.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class VeloraController {

    /** CrownBet wallet page (path route /gh/wallet — the frontend has no hash routing).
     *  Default landing after Velora checkout; when the browser return
     *  names another CrownBet origin it lands there instead. */
    static final String DEFAULT_CROWNBET_ORIGIN = "https://www.crownnbet.site";
    static final String WALLET_PAGE_URL = DEFAULT_CROWNBET_ORIGIN + "/gh/wallet";

    private final VeloraService veloraService;
    private final VeloraSettingsService settingsService;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/wallet/deposit/velora")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initiate(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(
                veloraService.initiateDeposit(user, request, req)));
    }

    @GetMapping("/api/wallet/deposit/velora/{reference}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.ok(
                veloraService.status(user, reference)));
    }

    @PostMapping("/api/webhooks/velora")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-AlphaPay-Signature", required = false) String signature,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("velora webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        VeloraSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        String secret = cfg == null ? null : cfg.secretKey();
        if (!VeloraSupport.verifySignature(secret, signature, rawBody)) {
            log.warn("velora webhook: invalid signature — "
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
            veloraService.handleCallback(event);
        } catch (Exception e) {
            // Verified signature but handling/verify failed (e.g. Velora
            // verify unreachable): 500 so Velora retries — credit is
            // idempotent on replay.
            log.error("velora webhook: handling failed — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }
        return ResponseEntity.ok("OK");
    }

    @GetMapping("/api/webhooks/velora")
    public ResponseEntity<Void> browserLanding(
            @RequestParam(value = "reference", required = false) String reference,
            HttpServletRequest request) {
        String location = MsportOrigin.crownBetOriginOrDefault(
                request, DEFAULT_CROWNBET_ORIGIN) + "/gh/wallet";
        if (reference != null && reference.matches("[A-Za-z0-9_-]{1,64}")) {
            location = location + "?reference=" + reference;
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, location)
                .build();
    }
}
