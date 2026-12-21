package com.speedbet.api.payment.paygate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.MsportGatewayService;
import com.speedbet.api.superadmin.PayGateSettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PayGate Ghana Mobile Money hosted checkout (MTN / Telecel / AT).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WHAT PAYGATE DOCUMENTS — AND WHAT IT DOES NOT (verified 2026-12-21)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Documented: POST {base}/payments with a Bearer secret key,
 * { amount (major units), currency: "GHS", description, redirect_url }
 * → 201 { checkout_url, id }. The customer approves on their phone at
 * the hosted checkout. 401 = invalid key, 403 = unapproved account.
 *
 * NOT documented: no status/verify endpoint, no webhook payload or
 * signature spec (the marketing page claims HMAC-signed webhooks for
 * success/failure, nothing more), no fee model, no metadata/reference
 * field. This controller is built defensively around those gaps —
 * nothing here invents a provider shape and calls it verified:
 *
 *   1. The pending intent row is written BEFORE the checkout URL is
 *      returned, so settlement always has a durable record to match.
 *   2. Settlement is webhook-first: the registered webhook URL carries
 *      a random per-deployment token (see PayGateSettingsService) —
 *      calls without it are rejected. When a webhook secret is
 *      configured AND a signature header arrives, HMAC-SHA256 over the
 *      raw body is verified too. The payload is parsed defensively
 *      (several id/outcome field spellings) and logged raw, so the
 *      first real webhook's shape is captured for tightening.
 *   3. The return page polls OUR status endpoint; redirect params are
 *      never trusted for crediting.
 *   4. If the webhook shape surprises us, the super-admin safety net
 *      (SuperAdminPayGateIntentsController) settles stuck deposits by
 *      eye from the PayGate dashboard — same credit-once path.
 *
 * MONEY BASIS: the customer is charged requested + 2.5% (parity with
 * the ShinobiPay MoMo flow); the wallet is credited the REQUESTED
 * amount recorded at creation, never a figure read back from the
 * provider. The webhook amount, when present, is cross-checked
 * against the stored total — a mismatch holds the deposit for admin
 * review instead of auto-crediting.
 *
 * The description sent to PayGate is neutral ("Wallet top-up") — no
 * site name, nothing bet-related (standing rule).
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PayGateController {

    private static final String REF_PREFIX = "pgdep-";
    private static final BigDecimal CUSTOMER_FEE_MULTIPLIER = new BigDecimal("1.025");

    // Hosted-create leash. PayGate's host is undocumented (placeholder
    // domain in the docs) and may cold-start like the other free-tier
    // gateways, so creation gets the same 60s as the AkwaPay create.
    // No retry: PayGate documents no idempotency key, and a blind retry
    // could mint a second payable checkout.
    private static final Duration CREATE_TIMEOUT = Duration.ofSeconds(60);

    private final PayGateSettingsService payGateSettings;
    private final MsportGatewayService msportGateway;
    private final PlatformSettingsService platformSettings;
    private final PayGatePendingIntentRepository intents;
    private final PayGateSettlementService settlement;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper objectMapper;

    @Value("${app.platform.frontend-url}")
    private String frontendUrl;

    /** Min deposit from the super-admin platform amounts — same floor as the MoMo flow. */
    private BigDecimal minDeposit() {
        return platformSettings.current().getMinDepositGhs();
    }

    // ─── Availability ─────────────────────────────────────────────────────────

    /**
     * Public read for the deposit wizard (covered by the
     * /api/public/** permitAll rule): whether PayGate is configured,
     * plus MSport's single active Ghana gateway. The wizard shows
     * the online-checkout method only when available is true AND
     * activeGateway is PAYGATE, and the direct-push method only when
     * activeGateway is AKWAPAY — one gateway in use at a time.
     * Nothing sensitive.
     */
    @GetMapping("/api/public/paygate/available")
    public ResponseEntity<ApiResponse<Map<String, Object>>> available() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", payGateSettings.configured());
        body.put("activeGateway", msportGateway.activeGateway());
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    // ─── Deposit init ─────────────────────────────────────────────────────────

    @PostMapping("/api/wallet/deposit/paygate/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDeposit(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        // Single-active Ghana gateway: PayGate deposits are refused
        // (409 GATEWAY_INACTIVE) while AkwaPay is MSport's active rail.
        // Status/webhook/admin-confirm completion is never blocked.
        msportGateway.requirePayGateActive();

        BigDecimal requested = parseAmount(req);
        if (requested.compareTo(minDeposit()) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit());
        }
        BigDecimal total = requested.multiply(CUSTOMER_FEE_MULTIPLIER).setScale(2, RoundingMode.HALF_UP);

        PayGateSettingsService.Resolved cfg = resolveOrThrow();

        String reference = buildReference(user.getId());

        // Durable record first: whatever happens next, settlement and
        // the admin safety net have a row to match against.
        PayGatePendingIntent intent = intents.save(PayGatePendingIntent.builder()
                .reference(reference)
                .userId(user.getId())
                .requestedAmountGhs(requested)
                .totalAmountGhs(total)
                .status(PayGatePendingIntent.STATUS_PENDING)
                .createdAt(Instant.now())
                .build());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", total);
        body.put("currency", "GHS");
        body.put("description", "Wallet top-up");
        body.put("redirect_url", frontendUrl + "/deposit?method=paygate&ref=" + reference);

        log.info("paygate init: userId='{}' requested={} total={} ref='{}'",
                user.getId(), requested, total, reference);

        Map.Entry<Integer, String> exchange;
        try {
            exchange = webClientBuilder.build()
                    .post().uri(cfg.baseUrl() + "/payments")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(respBody -> Map.entry(resp.statusCode().value(), respBody)))
                    .timeout(CREATE_TIMEOUT)
                    .block();
        } catch (Exception e) {
            PayGateSettingsService.PayGateFailure failure =
                    PayGateSettingsService.mapPayGateFailure(null, null, e);
            log.warn("paygate init: create unreachable ref='{}' code='{}' reason='{}'",
                    reference, failure.code(), failure.adminMessage());
            settlement.settleFailure(intent, "create unreachable (" + failure.code() + ")");
            throw new ApiException(failure.playerMessage(), HttpStatus.BAD_GATEWAY, failure.code());
        }
        if (exchange == null) {
            settlement.settleFailure(intent, "create returned an empty response");
            throw new ApiException("The payment service returned an empty response — please try again.",
                    HttpStatus.BAD_GATEWAY, "PAYGATE_FAILED");
        }

        int status = exchange.getKey();
        String responseBody = exchange.getValue();
        if (status < 200 || status >= 300) {
            PayGateSettingsService.PayGateFailure failure =
                    PayGateSettingsService.mapPayGateFailure(status, responseBody, null);
            log.warn("paygate init: create rejected ref='{}' status={} code='{}' reason='{}' body='{}'",
                    reference, status, failure.code(), failure.adminMessage(), truncate(responseBody, 300));
            settlement.settleFailure(intent, "create rejected (" + failure.code() + ")");
            throw new ApiException(failure.playerMessage(), HttpStatus.BAD_GATEWAY, failure.code());
        }

        Map<String, Object> parsed = parseJsonMap(responseBody);
        String checkoutUrl = firstString(parsed, "checkout_url", "checkoutUrl");
        String paygateId = firstString(parsed, "id", "payment_id");
        if (checkoutUrl == null || checkoutUrl.isBlank()) {
            log.error("paygate init: no checkout_url in PayGate response ref='{}' status={} body='{}'",
                    reference, status, truncate(responseBody, 500));
            settlement.settleFailure(intent, "create returned no checkout_url");
            throw new ApiException("The payment could not be started — please try again.",
                    HttpStatus.BAD_GATEWAY, "PAYGATE_FAILED");
        }
        if (paygateId == null || paygateId.isBlank()) {
            // The checkout exists but the webhook will have no id to
            // match on — the admin safety net settles by reference.
            log.warn("paygate init: no payment id in PayGate response ref='{}' body='{}'",
                    reference, truncate(responseBody, 500));
        }

        intent.setPaygateId(paygateId);
        intent.setCheckoutUrl(checkoutUrl);
        try {
            intents.save(intent);
        } catch (Exception e) {
            // The row from the first save still exists; only the id/url
            // update was lost. Return the checkout anyway — the admin
            // safety net can settle by reference.
            log.error("paygate init: could not store paygateId/checkoutUrl ref='{}' paygateId='{}'",
                    reference, paygateId, e);
        }

        log.info("paygate init: checkout created ref='{}' paygateId='{}'", reference, paygateId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkoutUrl", checkoutUrl);
        result.put("reference", reference);
        result.put("amount", requested);
        result.put("totalAmount", total);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── Deposit status (return-page poll) ────────────────────────────────────

    /**
     * Our DB status for one deposit — read-only, owner only, never
     * credits. The return page polls this after the hosted checkout
     * redirects back; the redirect params themselves prove nothing.
     */
    @GetMapping("/api/wallet/deposit/paygate/status/{reference}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> depositStatus(
            @AuthenticationPrincipal User user,
            @PathVariable String reference) {
        PayGatePendingIntent intent = intents.findById(reference)
                .filter(row -> row.getUserId().equals(user.getId()))
                .orElseThrow(() -> ApiException.notFound("Deposit not found."));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reference", intent.getReference());
        result.put("status", intent.getStatus());
        result.put("amount", intent.getRequestedAmountGhs());
        result.put("totalAmount", intent.getTotalAmountGhs());
        result.put("createdAt", intent.getCreatedAt());
        result.put("settledAt", intent.getSettledAt());
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── Webhook ──────────────────────────────────────────────────────────────

    /**
     * Settlement webhook (POST /api/webhooks/** is permitAll; identity
     * is proven here). Two gates, in order:
     *   1. The per-deployment token in the registered URL must match —
     *      this is the load-bearing check while PayGate's signature
     *      scheme is undocumented.
     *   2. When a webhook secret is configured AND a signature header
     *      arrives, HMAC-SHA256 over the raw body must verify.
     * The payload is then parsed defensively and logged raw. Unknown
     * or unmatched payloads answer 200 and never credit — the admin
     * safety net settles anything real by eye.
     */
    @PostMapping("/api/webhooks/paygate")
    public ResponseEntity<String> webhook(
            @RequestParam(value = "token", required = false) String token,
            @RequestHeader(value = "x-paygate-signature", required = false) String signatureA,
            @RequestHeader(value = "x-signature", required = false) String signatureB,
            @RequestHeader(value = "paygate-signature", required = false) String signatureC,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("paygate webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (!payGateSettings.webhookTokenMatches(token)) {
            log.warn("paygate webhook: token missing or mismatched — rejecting");
            return ResponseEntity.status(401).body("Invalid token");
        }

        String signature = firstNonBlank(signatureA, signatureB, signatureC);
        if (signature != null) {
            String secret = null;
            try {
                secret = payGateSettings.resolved().webhookSecret();
            } catch (Exception e) {
                log.warn("paygate webhook: webhook secret unreadable — cannot verify signature: {}",
                        e.getMessage());
            }
            if (secret == null || secret.isBlank()) {
                log.warn("paygate webhook: signature header present but no webhook secret configured — rejecting");
                return ResponseEntity.status(401).body("Signature cannot be verified");
            }
            if (!verifyHmac(rawBody, secret, signature)) {
                log.warn("paygate webhook: HMAC signature mismatch — rejecting");
                return ResponseEntity.status(401).body("Invalid signature");
            }
            log.info("paygate webhook: token + HMAC signature verified");
        } else {
            log.info("paygate webhook: token verified (no signature header present)");
        }

        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        log.info("paygate webhook raw payload: {}", truncate(rawText, 2000));

        Map<String, Object> payload = parseJsonMap(rawText);
        if (payload == null) {
            log.warn("paygate webhook: payload is not a JSON object — acknowledging without crediting");
            return ResponseEntity.ok("Ignored: unreadable payload");
        }

        String paygateId = firstString(payload, "id", "payment_id");
        String echoedReference = firstString(payload, "reference");
        String outcome = outcomeOf(payload);

        PayGatePendingIntent intent = null;
        if (paygateId != null && !paygateId.isBlank()) {
            intent = intents.findFirstByPaygateId(paygateId).orElse(null);
        }
        if (intent == null && echoedReference != null && !echoedReference.isBlank()) {
            intent = intents.findById(echoedReference).orElse(null);
            if (intent != null) {
                log.info("paygate webhook: matched by echoed reference='{}' (paygateId='{}')",
                        echoedReference, paygateId);
            }
        }
        if (intent == null) {
            log.warn("paygate webhook: no intent matches paygateId='{}' reference='{}' outcome='{}' — "
                            + "acknowledging without crediting; if this is a real payment, settle it from the admin list",
                    paygateId, echoedReference, outcome);
            return ResponseEntity.ok("Ignored: unknown payment");
        }

        if (outcome == null) {
            log.warn("paygate webhook: unrecognised outcome for ref='{}' paygateId='{}' — "
                    + "acknowledging without crediting", intent.getReference(), paygateId);
            return ResponseEntity.ok("Ignored: unknown outcome");
        }

        try {
            if (PayGatePendingIntent.STATUS_FAILED.equals(outcome)) {
                settlement.settleFailure(intent, "webhook");
                return ResponseEntity.ok("OK");
            }

            // Success shape: cross-check the amount when the payload
            // carries one. A mismatch holds the deposit for admin
            // review — never auto-credit a figure that disagrees with
            // what the customer was charged.
            BigDecimal payloadAmount = firstAmount(payload);
            if (payloadAmount != null
                    && payloadAmount.subtract(intent.getTotalAmountGhs()).abs()
                            .compareTo(new BigDecimal("0.01")) > 0) {
                log.error("paygate webhook: amount mismatch ref='{}' payload={} storedTotal={} "
                                + "requested={} — holding for admin review, NOT crediting",
                        intent.getReference(), payloadAmount,
                        intent.getTotalAmountGhs(), intent.getRequestedAmountGhs());
                return ResponseEntity.ok("Held: amount mismatch");
            }

            settlement.settleSuccess(intent, "webhook");
            return ResponseEntity.ok("OK");
        } catch (ApiException e) {
            log.error("paygate webhook: settlement failed ref='{}' — asking for a retry",
                    intent.getReference(), e);
            return ResponseEntity.status(500).body("Processing error");
        } catch (Exception e) {
            log.error("paygate webhook: unexpected error ref='{}' — asking for a retry",
                    intent.getReference(), e);
            return ResponseEntity.status(500).body("Processing error");
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Resolves settings for a deposit create, failing closed with
     * distinct codes: no key at all vs a stored key that no longer
     * decrypts. Player wording stays neutral either way.
     */
    private PayGateSettingsService.Resolved resolveOrThrow() {
        PayGateSettingsService.Resolved cfg;
        try {
            cfg = payGateSettings.resolved();
        } catch (IllegalStateException e) {
            log.error("paygate init: stored key unreadable — deposits refused until it is re-saved", e);
            throw ApiException.badRequest("PAYGATE_KEY_UNREADABLE",
                    "This payment method is not available right now — please try another method.");
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw ApiException.badRequest("PAYGATE_NOT_CONFIGURED",
                    "This payment method is not available right now — please try another method.");
        }
        return cfg;
    }

    private BigDecimal parseAmount(Map<String, Object> req) {
        Object raw = req == null ? null : req.get("amount");
        if (raw == null) throw ApiException.badRequest("Enter an amount.");
        try {
            BigDecimal amount = new BigDecimal(raw.toString().trim()).setScale(2, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) throw ApiException.badRequest("Enter a valid amount.");
            return amount;
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }
    }

    private String buildReference(UUID userId) {
        byte[] nonce = new byte[8];
        new SecureRandom().nextBytes(nonce);
        return REF_PREFIX + userId.toString().replace("-", "") + "-" + HexFormat.of().formatHex(nonce);
    }

    /** HMAC-SHA256 hex over the raw body; accepts an optional sha256= prefix. */
    private boolean verifyHmac(byte[] rawBody, String secret, String presented) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = HexFormat.of().formatHex(mac.doFinal(rawBody));
            String given = presented.trim().toLowerCase();
            if (given.startsWith("sha256=")) given = given.substring("sha256=".length());
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    given.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("paygate webhook: HMAC verification errored — rejecting: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Defensive outcome read: status / state / event / type at the top
     * level or nested under data. Failure words are checked first so
     * "unsuccessful" can never read as success. Null = unrecognised.
     */
    private String outcomeOf(Map<String, Object> payload) {
        StringBuilder text = new StringBuilder();
        for (String key : new String[]{"status", "state", "event", "type"}) {
            String value = firstString(payload, key);
            if (value != null) text.append(value.toLowerCase()).append(' ');
        }
        String combined = text.toString();
        if (combined.isBlank()) return null;
        for (String word : new String[]{"fail", "cancel", "expired", "declined", "rejected", "unsuccessful"}) {
            if (combined.contains(word)) return PayGatePendingIntent.STATUS_FAILED;
        }
        for (String word : new String[]{"success", "succeeded", "completed", "paid", "approved"}) {
            if (combined.contains(word)) return PayGatePendingIntent.STATUS_SUCCEEDED;
        }
        return null;
    }

    /** First string value among the keys, top level or nested under data. */
    @SuppressWarnings("unchecked")
    private String firstString(Map<String, Object> payload, String... keys) {
        if (payload == null) return null;
        for (String key : keys) {
            Object value = payload.get(key);
            if (value != null && !value.toString().isBlank()) return value.toString();
        }
        Object data = payload.get("data");
        if (data instanceof Map) {
            Map<String, Object> nested = (Map<String, Object>) data;
            for (String key : keys) {
                Object value = nested.get(key);
                if (value != null && !value.toString().isBlank()) return value.toString();
            }
        }
        return null;
    }

    /** Payload amount in major units (amount / data.amount), or null when absent/unreadable. */
    @SuppressWarnings("unchecked")
    private BigDecimal firstAmount(Map<String, Object> payload) {
        Object raw = payload.get("amount");
        if (raw == null && payload.get("data") instanceof Map) {
            raw = ((Map<String, Object>) payload.get("data")).get("amount");
        }
        if (raw == null) return null;
        try {
            return new BigDecimal(raw.toString().trim());
        } catch (Exception e) {
            log.warn("paygate webhook: unreadable payload amount '{}'", raw);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonMap(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return (Map<String, Object>) objectMapper.readValue(body, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
