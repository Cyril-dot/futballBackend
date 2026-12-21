package com.speedbet.api.payment.akwapay;

import com.speedbet.api.chat.AdminUpgradeChatService;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.superadmin.AkwaPaySettingsService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.MsportGatewayService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.MathContext;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * AkwaPay (ShinobiPay) payment integration.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * CURRENT IMPLEMENTATION (upgraded 2026-10-08) — READ BEFORE DEBUGGING
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * ShinobiPay's live rail is now LibertePay 360Pay, reached through its own
 * proxy chain. What that means for this controller:
 *
 *   1. GHS MOBILE MONEY ONLY. Card / USSD / bank-transfer intents are
 *      rejected by the gateway now. Every intent this controller creates is
 *      method=mobile_money with network MTN, TELECEL or AIRTELTIGO.
 *
 *   2. CREATING AN INTENT SENDS THE PROMPT IMMEDIATELY. There is no
 *      deferred creation in the current API: POST /v1/payment_intents
 *      requires method + network + customer.phone and starts the collection
 *      at once, answering next_action.type = "await_prompt". The hosted
 *      checkout page (checkout_url in the same response) is a completion /
 *      recovery surface for that intent, not an alternative creation path —
 *      which is why /api/wallet/deposit/akwapay/checkout also needs the
 *      phone number and simply returns the intent + its checkout_url.
 *
 *   3. THE OTP FLOW ({@link #submitOtp}) IS DORMANT on this rail — MoMo
 *      collections are push prompts, there is no OTP step. The endpoint is
 *      kept for gateways that still use one.
 *
 *   4. CUSTOMER SURCHARGE. ShinobiPay adds 2.5% ON TOP of the amount
 *      at the prompt — the customer pays amount + surcharge, and the
 *      webhook's data.amount is that grossed figure. What we credit
 *      is ALWAYS the original deposit amount recorded in the pending
 *      intent at creation, never the grossed webhook figure (bug
 *      fixed 2026-10-31: the webhook handler used to credit
 *      data.amount directly, so a GHS 150 deposit credited GHS
 *      153.75 to the player).
 *
 *   5. CREDENTIALS LIVE AND DIE WITH THE SHINOBIPAY MERCHANT. The API key
 *      and webhook secret belong to a merchant account + a registered
 *      webhook endpoint inside ShinobiPay, and are set in the super
 *      admin panel (stored encrypted, Railway env is the fallback) via
 *      AkwaPaySettingsService — a key saved in the panel takes effect
 *      without a restart. If that merchant or endpoint is ever
 *      deleted/recreated, BOTH values must be rotated to the new ones
 *      or every deposit fails (401 on create, bad signature on webhooks).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * REFERENCE FORMAT — HYPHENS NOT UNDERSCORES
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * References use hyphens as separators (kept from the original format —
 * in-flight references must stay parseable by {@link #parseReference}):
 *
 *     sbdep-<32-hex userId>-<8-hex nonce>     wallet deposit
 *     sbadm-<32-hex userId>-<8-hex nonce>     admin upgrade
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WHY customer.email IS SYNTHETIC (PER-ATTEMPT)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * The email sent as customer.email is unique per attempt via
 * plus-addressing: kojo@gmail.com → kojo+1724449830123@gmail.com. This
 * keeps gateway-side customer records from colliding across attempts.
 * The real email travels in metadata for audit.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * RELIABILITY GUARANTEE
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Settlement is WEBHOOK-ONLY (owner's order, 2026-10-09). An earlier
 * design also ran a reconciliation sweep that polled AkwaPay for pending
 * intents and credited from the poll; in production that path
 * double-credited wallets and marked transactions successful, so it was
 * removed entirely. A deposit or upgrade now settles ONLY when the
 * signed payment_intent.succeeded webhook lands; credits dedupe via
 * WalletService.credit() (409 on duplicate reference). If a webhook is
 * genuinely lost, the payment is credited by hand — never by a poller.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WEBHOOK PAYLOAD
 * ─────────────────────────────────────────────────────────────────────────────
 *
 *   {
 *     "id":         "evt_<chargePublicId>",
 *     "type":       "payment_intent.succeeded",
 *     "sequence":   <int>,
 *     "created_at": "<ISO-8601>",
 *     "data": {
 *       "intent_id": "<pi_...>",
 *       "amount":    <integer pesewas>,
 *       "currency":  "GHS",
 *       "reference": "<your reference string>",
 *       "status":    "succeeded"
 *     }
 *   }
 *
 * Delivery is at-least-once. Deduped inside WalletService.credit() via the
 * reference (409 → skip).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * COMMISSION CREDITING — ALIGNED WITH PAYSTACK PATTERN (2026-08-25)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Same rule as PaystackMobileMoneyController.handleDeposit: as soon as the
 * depositing user's wallet is successfully credited, referral commission is
 * attributed unconditionally in the same call — no separate flag, no extra
 * gating condition beyond "the deposit credit succeeded". Commission failure
 * is caught and logged but never rolls back the deposit, matching Paystack.
 */
@Slf4j
@EnableScheduling
@RestController
@RequiredArgsConstructor
public class AkwaPayController {

    private static final int    ADMIN_UPGRADE_FEE_PESEWAS = 20_000; // GHS 200 × 100
    private static final String UPGRADE_INTENT_ADMIN      = "admin";

    private static final BigDecimal ADMIN_COMMISSION_RATE = new BigDecimal("0.70");

    // Hyphens only — Flutterwave rejects underscores in tx_ref.
    private static final String REF_PREFIX_DEPOSIT = "sbdep-";
    private static final String REF_PREFIX_ADMIN   = "sbadm-";

    private final Duration akwapayTimeout      = Duration.ofSeconds(8);
    // Intent creation gets a much longer leash: the ShinobiPay API runs on a
    // free-tier host that can cold-start for ~60s, and a 15s timeout turned
    // every cold start into a failed deposit. Retrying a create is safe —
    // the same Idempotency-Key and the same reference are replayed, so the
    // API deduplicates instead of double-charging.
    private final Duration akwapayCreateTimeout = Duration.ofSeconds(60);
    private final long     akwapayRetryAttempts = 2;

    private static final long     SIGNATURE_TOLERANCE_SECONDS = 300;
    private static final Map<String, String> GH_NETWORK_PREFIXES = new LinkedHashMap<>();
    static {
        for (var p : new String[]{"024", "025", "053", "054", "055", "059"}) GH_NETWORK_PREFIXES.put(p, "MTN");
        for (var p : new String[]{"020", "050"})                             GH_NETWORK_PREFIXES.put(p, "TELECEL");
        for (var p : new String[]{"026", "027", "056", "057"})               GH_NETWORK_PREFIXES.put(p, "AIRTELTIGO");
    }

    private final WalletService                  walletService;
    private final UserService                    userService;
    private final AdminUpgradeChatService        adminUpgradeChatService;
    private final ReferralService                referralService;
    private final AkwaPayPendingIntentRepository pendingIntents;
    private final WebClient.Builder              webClientBuilder;
    private final ObjectMapper                   objectMapper;
    private final PlatformSettingsService platformSettings;
    private final AkwaPaySettingsService  akwaPaySettings;
    private final GhanaGatewayService     ghanaGateway;
    private final MsportGatewayService    msportGateway;

    @Value("${app.platform.frontend-url}")           private String     frontendUrl;

    /** Min deposit from the super-admin platform amounts (env default lives in the settings service). */
    private BigDecimal minDeposit() { return platformSettings.current().getMinDepositGhs(); }

    // ─── Deposit Init ─────────────────────────────────────────────────────────

    @PostMapping("/api/wallet/deposit/akwapay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDeposit(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {

        // Single-active Ghana gateway: CrownBet AkwaPay deposits are
        // refused (409 GATEWAY_INACTIVE) while Velora is active, and
        // MSport AkwaPay deposits while PayGate is MSport's active rail.
        ghanaGateway.requireAkwaPayActive(user, request);
        msportGateway.requireAkwaPayActive(request);

        var amount = new BigDecimal(req.get("amount").toString());
        if (amount.compareTo(minDeposit()) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit());

        var amountPesewas = amount
                .multiply(BigDecimal.valueOf(100), MathContext.DECIMAL64)
                .intValue();

        var reference = buildReference(REF_PREFIX_DEPOSIT, user.getId());

        var phone        = req.get("phone")   == null ? null : req.get("phone").toString();
        var requestedNet = req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initDeposit: userId='{}' amount={} pesewas={} ref='{}' requestedNetwork='{}' resolvedNetwork='{}'",
                user.getId(), amount, amountPesewas, reference, requestedNet, network);

        var response = akwapayCreateIntent(
                amountPesewas,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/wallet?payment=success",
                Map.of("userId", user.getId().toString(), "purpose", "deposit",
                        "email", user.getEmail())
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), amount, false);

        log.info("initDeposit: intent='{}' status='{}' next_action='{}' for userId='{}'",
                intentId, response.get("status"), nextActionType(response), user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    // ─── Deposit Init — hosted checkout variant ───────────────────────────────

    /**
     * The frontend's "Use hosted checkout instead" path. Under the current
     * ShinobiPay API there is no phone-less intent creation — an intent IS
     * the collection — so this creates the same intent as initDeposit and
     * returns the API response, whose checkout_url is what the frontend
     * sends the user to. The prompt is sent at creation; the hosted page is
     * where the user watches / completes it. Settlement arrives through the
     * same webhook as a direct deposit (pending intent recorded).
     */
    @PostMapping("/api/wallet/deposit/akwapay/checkout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initDepositCheckout(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {

        ghanaGateway.requireAkwaPayActive(user, request);
        msportGateway.requireAkwaPayActive(request);

        var amount = new BigDecimal(req.get("amount").toString());
        if (amount.compareTo(minDeposit()) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit());

        var phone = req.get("phone") == null ? null : req.get("phone").toString();
        if (phone == null || phone.isBlank())
            throw ApiException.badRequest(
                    "Enter the mobile money number — hosted checkout still sends the payment prompt to a number.");

        var amountPesewas = amount
                .multiply(BigDecimal.valueOf(100), MathContext.DECIMAL64)
                .intValue();

        var reference = buildReference(REF_PREFIX_DEPOSIT, user.getId());

        var requestedNet = req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initDepositCheckout: userId='{}' amount={} ref='{}' network='{}'",
                user.getId(), amount, reference, network);

        var response = akwapayCreateIntent(
                amountPesewas,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/wallet?payment=success",
                Map.of("userId", user.getId().toString(), "purpose", "deposit",
                        "channel", "hosted_checkout", "email", user.getEmail())
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), amount, false);

        log.info("initDepositCheckout: intent='{}' status='{}' checkout_url present={} for userId='{}'",
                intentId, response.get("status"), response.get("checkout_url") != null, user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    // ─── Deposit Verify (verify-first) ────────────────────────────────────────

    /**
     * Verify-first step for MoMo deposits (ShinobiPay POST /v1/verify-number,
     * owner order 2026-10-31). The frontend calls this BEFORE initDeposit:
     * the customer sees the account holder's name and the exact total and
     * confirms, and only then does the frontend call init (which sends the
     * prompt). This endpoint NEVER sends a prompt itself and creates no
     * intent. The ShinobiPay secret key stays server-side — the frontend
     * never calls the ShinobiPay API directly.
     *
     * Response is always HTTP 200 with a normalized envelope so every
     * frontend branches the same way (no HTTP-error branching):
     *   verified=true  → account_name, can_prompt=true, amount block —
     *                    show "You're paying {total_display} to
     *                    {account_name}. Confirm?" and call init on confirm.
     *   verified=true, reason=proceed_without_check → the name/number
     *                    check could not run (ShinobiPay 502 / unreachable /
     *                    malformed / not configured) or the number came back
     *                    as no_account — the check is advisory-only and
     *                    NEVER blocks (owner order 2026-11-29: the payment
     *                    goes through with or without name/number checking).
     *                    account_name and amount are null; the frontend
     *                    shows the confirm without a name and calls init —
     *                    the prompt itself is the final check.
     * Bad input (missing/invalid amount or phone, unresolvable network,
     * below-minimum amount) → 400, same rules as initDeposit.
     * No automatic retry: each verification is a provider call against
     * the same daily quota, so the customer retries, not the code.
     */
    @SuppressWarnings("unchecked")
    @PostMapping("/api/wallet/deposit/akwapay/verify")
    public ResponseEntity<ApiResponse<Map<String, Object>>> verifyDeposit(
            @AuthenticationPrincipal User user,
            HttpServletRequest request,
            @RequestBody Map<String, Object> req) {

        // Pre-deposit number check — part of starting an AkwaPay
        // deposit, so it follows the single-active gateway rule.
        // (Status/OTP/webhook completion below is never blocked.)
        ghanaGateway.requireAkwaPayActive(user, request);
        msportGateway.requireAkwaPayActive(request);

        Object rawAmount = req.get("amount");
        if (rawAmount == null || rawAmount.toString().isBlank())
            throw ApiException.badRequest("Enter an amount to verify.");
        final BigDecimal amount;
        try {
            amount = new BigDecimal(rawAmount.toString());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Enter a valid amount to verify.");
        }
        if (amount.compareTo(minDeposit()) < 0)
            throw ApiException.badRequest("Minimum deposit is GHS " + minDeposit());

        var phone = req.get("phone") == null ? null : req.get("phone").toString();
        if (phone == null || phone.isBlank())
            throw ApiException.badRequest("Enter the mobile money number to verify.");

        var requestedNet = req.get("network") == null ? null : req.get("network").toString();
        var network = resolveNetwork(requestedNet, phone);

        var amountPesewas = amount
                .multiply(BigDecimal.valueOf(100), MathContext.DECIMAL64)
                .intValue();

        // Resolve fresh on every call: a key saved in the panel minutes
        // ago applies immediately, with no restart. Never call ShinobiPay
        // with an empty bearer <redacted> — fail closed instead.
        var cfg = akwaPaySettings.resolved();
        if (cfg.secretKey() == null || cfg.secretKey().isBlank() || cfg.baseUrl() == null || cfg.baseUrl().isBlank()) {
            log.warn("verifyDeposit: ShinobiPay secret/base-url not configured for userId='{}'", user.getId());
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        var body = new HashMap<String, Object>();
        body.put("phone", phone);
        body.put("network", network.toUpperCase());
        body.put("amount_minor", amountPesewas);

        Map.Entry<Integer, Map<String, Object>> exchange;
        try {
            exchange = webClientBuilder.build()
                    .post().uri(cfg.baseUrl() + "/verify-number")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .exchangeToMono(resp -> resp.bodyToMono(Map.class)
                            .defaultIfEmpty(new HashMap<String, Object>())
                            .map(parsed -> Map.entry(resp.statusCode().value(), (Map<String, Object>) parsed)))
                    // Same 60s leash as intent creation: the ShinobiPay API
                    // cold-starts for ~60s, and verify is one-shot (no
                    // retry — quota), so waiting beats failing.
                    .timeout(akwapayCreateTimeout)
                    .block();
        } catch (Exception ex) {
            log.warn("verifyDeposit: ShinobiPay verify unreachable for userId='{}' network='{}': {}",
                    user.getId(), network, ex.getMessage());
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        if (exchange == null) {
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        int status = exchange.getKey();
        Map<String, Object> up = exchange.getValue();

        if (status == 502) {
            log.warn("verifyDeposit: ShinobiPay verify 502 for userId='{}' network='{}'", user.getId(), network);
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        if (status < 200 || status >= 300) {
            log.warn("verifyDeposit: ShinobiPay verify status={} for userId='{}' network='{}'", status, user.getId(), network);
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        Object verifiedFlag = up.get("verified");
        if (Boolean.TRUE.equals(verifiedFlag)) {
            var out = new HashMap<String, Object>();
            out.put("verified", true);
            out.put("account_name", up.get("account_name"));
            out.put("can_prompt", true);
            out.put("phone", up.get("phone") != null ? up.get("phone") : phone);
            out.put("network", up.get("network") != null ? up.get("network") : network);
            out.put("amount", up.get("amount") instanceof Map<?, ?> ? up.get("amount") : null);
            out.put("reason", "ok");
            out.put("message", null);
            log.info("verifyDeposit: verified userId='{}' network='{}' account='{}'",
                    user.getId(), network, up.get("account_name"));
            return ResponseEntity.ok(ApiResponse.ok(out));
        }

        if (Boolean.FALSE.equals(verifiedFlag)) {
            log.info("verifyDeposit: no_account userId='{}' network='{}'", user.getId(), network);
            return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
        }

        log.warn("verifyDeposit: malformed ShinobiPay verify body for userId='{}' network='{}'", user.getId(), network);
        return ResponseEntity.ok(ApiResponse.ok(proceedWithoutCheck(phone, network)));
    }

    /**
     * Fail-open response (owner order 2026-11-29): the name/number check is
     * advisory-only and never blocks a payment. The frontend's verified=true
     * branch shows the confirm (no name, no provider total) and calls init —
     * the prompt itself is the final check. Reason is a single value so no
     * frontend can branch on it to block; the underlying cause is already
     * in the server logs at the call site.
     */
    private Map<String, Object> proceedWithoutCheck(String phone, String network) {
        var out = new HashMap<String, Object>();
        out.put("verified", true);
        out.put("account_name", null);
        out.put("can_prompt", true);
        out.put("phone", phone);
        out.put("network", network);
        out.put("amount", null);
        out.put("reason", "proceed_without_check");
        out.put("message", null);
        return out;
    }

    // ─── Admin Upgrade Init ───────────────────────────────────────────────────

    @PostMapping("/api/user/upgrade-to-admin/akwapay/init")
    public ResponseEntity<ApiResponse<Map<String, Object>>> initAdminUpgrade(
            @AuthenticationPrincipal User user,
            @RequestBody(required = false) Map<String, Object> req) {

        if (user.getRole().name().equals("ADMIN"))
            throw ApiException.badRequest("You are already an Admin.");

        var reference = buildReference(REF_PREFIX_ADMIN, user.getId());

        var phone        = req == null || req.get("phone")   == null ? null : req.get("phone").toString();
        var requestedNet = req == null || req.get("network") == null ? null : req.get("network").toString();
        var network      = resolveNetwork(requestedNet, phone);

        log.info("initAdminUpgrade: userId='{}' email='{}' ref='{}' requestedNetwork='{}' resolvedNetwork='{}'",
                user.getId(), user.getEmail(), reference, requestedNet, network);

        var upgradeAmountGhs = BigDecimal.valueOf(ADMIN_UPGRADE_FEE_PESEWAS)
                .divide(BigDecimal.valueOf(100), MathContext.DECIMAL64);

        var response = akwapayCreateIntent(
                ADMIN_UPGRADE_FEE_PESEWAS,
                reference,
                user.getEmail(),
                phone,
                network,
                frontendUrl + "/app/upgrade?payment=success",
                Map.of(
                        "userId",        user.getId().toString(),
                        "upgradeIntent", UPGRADE_INTENT_ADMIN,
                        "email",         user.getEmail()
                )
        );

        var intentId = String.valueOf(response.get("id"));
        recordPending(reference, intentId, user.getId(), upgradeAmountGhs, true);

        log.info("initAdminUpgrade: intent='{}' status='{}' for userId='{}'",
                intentId, response.get("status"), user.getId());

        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    private void recordPending(String reference, String intentId, UUID userId,
                               BigDecimal amountGhs, boolean adminUpgrade) {
        try {
            pendingIntents.save(new AkwaPayPendingIntent(
                    reference, intentId, userId, amountGhs, adminUpgrade, Instant.now(), 0, null));
            log.info("recordPending: ref='{}' intent='{}' persisted — settles only when the webhook lands",
                    reference, intentId);
        } catch (Exception e) {
            log.error("recordPending: FAILED to persist ref='{}' intent='{}' userId='{}' amount={} — " +
                            "this payment can now only be credited by webhook or by hand. Investigate.",
                    reference, intentId, userId, amountGhs, e);
        }
    }

    // ─── Status probe (read only) ─────────────────────────────────────────────

    @GetMapping("/api/wallet/deposit/akwapay/status/{intentId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @AuthenticationPrincipal User user,
            @PathVariable String intentId) {

        var cfg = akwaPaySettings.resolved();
        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) webClientBuilder.build()
                .get().uri(cfg.baseUrl() + "/payment_intents/" + intentId)
                .header("Authorization", "Bearer " + cfg.secretKey())
                .retrieve()
                .onStatus(
                        s -> s.isError(),
                        r -> r.bodyToMono(String.class).map(body -> {
                            log.error("AkwaPay status probe error: status={} body={}", r.statusCode(), body);
                            return new RuntimeException("AkwaPay returned " + r.statusCode());
                        })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayTimeout)
                .block();

        if (result == null) throw new RuntimeException("AkwaPay returned an empty response.");

        log.info("status: userId='{}' intent='{}' status='{}'",
                user.getId(), intentId, result.get("status"));

        // Active reconcile (owner order 2026-12-18): a lost/delayed
        // webhook must not leave a paid deposit stuck on "confirming".
        // When the provider itself reports success for an intent we
        // recorded for THIS user, settle from the recorded amount.
        // WalletService dedupes on reference (409), so a webhook racing
        // this poll can never double-credit.
        String providerStatus = String.valueOf(result.get("status")).toLowerCase();
        if (providerStatus.equals("succeeded") || providerStatus.equals("success")
                || providerStatus.equals("completed") || providerStatus.equals("paid")) {
            var pending = pendingIntents.findByIntentId(intentId);
            if (pending.isPresent() && pending.get().getUserId().equals(user.getId())) {
                var row = pending.get();
                if (row.isAdminUpgrade()) {
                    handleAdminUpgrade(row.getUserId(), row.getReference(), row.getAmountGhs(), intentId);
                } else {
                    handleDeposit(row.getUserId(), row.getReference(), row.getAmountGhs(), intentId);
                }
                deletePending(row.getReference(), "settled by status poll reconcile");
                result.put("credited", true);
            } else if (pending.isEmpty()) {
                // Row gone = webhook already settled it.
                result.put("credited", true);
            }
        }

        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── Background reconcile (stuck-pending safety net) ─────────────────────

    /**
     * Owner order 2026-12-18: a pending deposit must never strand the
     * customer — the confirming UI can be dismissed and a new deposit
     * started while an intent is still pending, so the server verifies
     * recent pending intents on its own. Provider success settles from
     * the recorded amount exactly as the status-poll reconcile does;
     * WalletService dedupes on reference (409), so sweep + webhook +
     * poll racing can never double-credit. Rows older than 24h stop
     * being polled; terminal-failed rows are kept (a late webhook then
     * still credits the recorded original amount). Bounded per run.
     */
    @Scheduled(fixedDelay = 90_000, initialDelay = 60_000)
    public void reconcilePendingIntents() {
        List<AkwaPayPendingIntent> rows;
        try {
            rows = pendingIntents.findByCreatedAtAfterOrderByCreatedAtAsc(
                    Instant.now().minus(Duration.ofHours(24)), PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("akwapay reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        if (rows.isEmpty()) return;
        var cfg = akwaPaySettings.resolved();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) return;
        for (var row : rows) {
            try {
                @SuppressWarnings("unchecked")
                var result = (Map<String, Object>) webClientBuilder.build()
                        .get().uri(cfg.baseUrl() + "/payment_intents/" + row.getIntentId())
                        .header("Authorization", "Bearer " + cfg.secretKey())
                        .retrieve()
                        .bodyToMono(Map.class)
                        .timeout(akwapayTimeout)
                        .block();
                if (result == null) continue;
                String providerStatus = String.valueOf(result.get("status")).toLowerCase();
                if (providerStatus.equals("succeeded") || providerStatus.equals("success")
                        || providerStatus.equals("completed") || providerStatus.equals("paid")) {
                    log.info("akwapay reconcile: intent='{}' provider success — settling ref='{}'",
                            row.getIntentId(), row.getReference());
                    if (row.isAdminUpgrade()) {
                        handleAdminUpgrade(row.getUserId(), row.getReference(),
                                row.getAmountGhs(), row.getIntentId());
                    } else {
                        handleDeposit(row.getUserId(), row.getReference(),
                                row.getAmountGhs(), row.getIntentId());
                    }
                    deletePending(row.getReference(), "settled by background reconcile");
                } else if (providerStatus.equals("failed") || providerStatus.equals("cancelled")
                        || providerStatus.equals("canceled") || providerStatus.equals("expired")) {
                    log.info("akwapay reconcile: intent='{}' provider status='{}' — row kept for late webhook",
                            row.getIntentId(), providerStatus);
                }
            } catch (Exception e) {
                log.warn("akwapay reconcile: intent='{}' verify failed: {}",
                        row.getIntentId(), e.getMessage());
            }
        }
        log.info("akwapay reconcile: checked {} pending intent(s)", rows.size());
    }

    // ─── OTP submission ───────────────────────────────────────────────────────

    @PostMapping("/api/wallet/deposit/akwapay/otp")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submitOtp(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {

        var intentId     = req.get("intentId")     == null ? "" : req.get("intentId").toString().trim();
        var clientSecret = req.get("clientSecret") == null ? "" : req.get("clientSecret").toString().trim();
        var otp          = req.get("otp")          == null ? "" : req.get("otp").toString().trim();

        if (intentId.isBlank() || clientSecret.isBlank() || otp.isBlank())
            throw ApiException.badRequest("intentId, clientSecret and otp are all required");

        log.info("submitOtp: userId='{}' intent='{}'", user.getId(), intentId);

        var akwapayRoot = akwaPaySettings.resolved().baseUrl().replaceAll("/v1.*$", "");

        URI validateUri = UriComponentsBuilder
                .fromUriString(akwapayRoot + "/v1/checkout/" + intentId + "/validate")
                .queryParam("cs", clientSecret)
                .build()
                .toUri();

        log.info("submitOtp: forwarding to AkwaPay uri='{}'", validateUri);

        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) webClientBuilder.build()
                .post()
                .uri(validateUri)
                .header("Content-Type", "application/json")
                .bodyValue(Map.of("otp", otp))
                .retrieve()
                .onStatus(
                        s -> s.isError(),
                        r -> r.bodyToMono(String.class).map(body -> {
                            log.error("submitOtp: AkwaPay error status={} body={} intent='{}'",
                                    r.statusCode(), body, intentId);
                            return new RuntimeException(
                                    "AkwaPay returned " + r.statusCode() + ": " + body);
                        })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayTimeout)
                .block();

        if (result == null) throw new RuntimeException("AkwaPay returned an empty response for OTP validation.");

        log.info("submitOtp: intent='{}' akwapay_result='{}' — push prompt now in flight if OTP was accepted",
                intentId, result);

        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    // ─── Webhook ──────────────────────────────────────────────────────────────

    @PostMapping("/api/webhooks/akwapay")
    public ResponseEntity<String> webhook(
            @RequestHeader(value = "X-AkwaPay-Signature",   required = false) String signature,
            @RequestHeader(value = "X-AkwaPay-Event-Type",  required = false) String headerEventType,
            @RequestHeader(value = "X-AkwaPay-Delivery-Id", required = false) String deliveryId,
            HttpServletRequest request) {

        byte[] rawBody;
        try {
            rawBody = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            log.error("AkwaPay webhook: failed to read request body", e);
            return ResponseEntity.status(400).body("Failed to read body");
        }

        if (signature == null || signature.isBlank()) {
            log.warn("AkwaPay webhook: missing X-AkwaPay-Signature header, delivery='{}'", deliveryId);
            return ResponseEntity.status(400).body("Missing signature");
        }

        if (!verifySignature(rawBody, signature)) {
            log.warn("AkwaPay webhook: invalid signature, delivery='{}' eventType='{}' — " +
                            "check AKWAPAY_WEBHOOK_SECRET matches the whsec_ for this endpoint",
                    deliveryId, headerEventType);
            return ResponseEntity.status(400).body("Invalid signature");
        }

        try {
            @SuppressWarnings("unchecked")
            var event = (Map<String, Object>) objectMapper
                    .readValue(new String(rawBody, StandardCharsets.UTF_8), Map.class);

            var eventId   = String.valueOf(event.get("id"));
            var eventType = String.valueOf(event.get("type"));
            var sequence  = event.get("sequence");

            log.info("AkwaPay webhook: event='{}' type='{}' sequence={} delivery='{}'",
                    eventId, eventType, sequence, deliveryId);

            if (!"payment_intent.succeeded".equals(eventType)) {
                log.info("AkwaPay webhook: ignoring event type='{}' (event='{}')", eventType, eventId);
                return ResponseEntity.ok("Ignored");
            }

            @SuppressWarnings("unchecked")
            var data = (Map<String, Object>) event.get("data");
            if (data == null) {
                log.error("AkwaPay webhook: no data block on event='{}'", eventId);
                return ResponseEntity.status(400).body("Missing data");
            }

            var reference = data.get("reference") == null ? null : data.get("reference").toString();
            var intentId  = data.get("intent_id") == null ? "" : data.get("intent_id").toString();

            if (reference == null || reference.isBlank()) {
                log.error("AkwaPay webhook: no reference on event='{}' intent='{}'", eventId, intentId);
                return ResponseEntity.status(400).body("Missing reference");
            }

            var amountPesewas = Long.parseLong(data.get("amount").toString());
            var webhookAmount = BigDecimal.valueOf(amountPesewas)
                    .divide(BigDecimal.valueOf(100), MathContext.DECIMAL64);

            // Credit the amount the customer agreed to, NOT the
            // grossed prompt total. ShinobiPay's webhook amount is
            // requested + 2.5% (a GHS 150 deposit arrives as 153.75),
            // and crediting it directly over-credits the player by
            // the fee on every deposit. The pending intent recorded
            // the original amount at creation — that is the credit
            // amount, exactly as its own javadoc promises. If the
            // pending row is gone (e.g. a redelivery after an
            // earlier settle, which WalletService dedupes by
            // reference anyway), fall back to the webhook amount
            // rather than failing a real payment.
            var amount = pendingIntents.findById(reference)
                    .map(AkwaPayPendingIntent::getAmountGhs)
                    .orElse(webhookAmount);
            if (amount.compareTo(webhookAmount) != 0) {
                log.info("AkwaPay webhook: crediting original GHS {} for ref='{}' (webhook grossed figure was GHS {})",
                        amount, reference, webhookAmount);
            }

            var parsed = parseReference(reference);
            if (parsed == null) {
                log.warn("AkwaPay webhook: unrecognised reference '{}' on event='{}' intent='{}' " +
                                "amount={} — returning 200 so AkwaPay stops retrying an unroutable event. " +
                                "If this is a real customer payment, credit it manually.",
                        reference, eventId, intentId, amount);
                return ResponseEntity.ok("Ignored: foreign reference");
            }

            if (parsed.adminUpgrade()) {
                handleAdminUpgrade(parsed.userId(), reference, amount, intentId);
            } else {
                handleDeposit(parsed.userId(), reference, amount, intentId);
            }

            deletePending(reference, "settled by webhook");

        } catch (ApiException e) {
            log.error("AkwaPay webhook: bad request — {}", e.getMessage(), e);
            return ResponseEntity.status(400).body("Bad request: " + e.getMessage());
        } catch (Exception e) {
            log.error("AkwaPay webhook: unexpected error — will be retried", e);
            return ResponseEntity.status(500).body("Processing error");
        }

        return ResponseEntity.ok("OK");
    }

    private void deletePending(String reference, String why) {
        try {
            if (pendingIntents.existsById(reference)) {
                pendingIntents.deleteById(reference);
                log.info("deletePending: ref='{}' removed from pending ledger ({})", reference, why);
            }
        } catch (Exception e) {
            log.warn("deletePending: could not remove ref='{}' ({}) — the pending row stays until a webhook settles it: {}",
                    reference, why, e.getMessage());
        }
    }

    // ─── Private handlers ─────────────────────────────────────────────────────

    /**
     * Matches PaystackMobileMoneyController.handleDeposit exactly:
     * 1. Credit the wallet.
     * 2. Immediately, unconditionally attribute referral commission on the
     *    same successful credit — no separate gate, no missing call path.
     * 3. Commission failures are caught/logged but never roll back the credit.
     */
    private void handleDeposit(UUID userId, String ref, BigDecimal amount, String intentId) {
        log.info("handleDeposit: userId='{}' amount={} ref='{}' intent='{}'",
                userId, amount, ref, intentId);
        try {
            walletService.credit(userId, amount, TxKind.DEPOSIT, ref,
                    Map.of("provider", "akwapay", "reference", ref, "intentId", intentId));
            log.info("handleDeposit: GHS {} credited to userId='{}' ref='{}'", amount, userId, ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleDeposit: duplicate ref='{}' already processed — skipping", ref);
                // 409 one-shot fix: the wallet was already credited on a
                // previous attempt — attribute now (idempotent per ref) so
                // the commission is not lost if the first attempt's
                // attribution failed or was skipped.
                try {
                    referralService.attributeCommission(userId, amount, ref);
                } catch (Exception attributionEx) {
                    log.error("handleDeposit: commission attribution on duplicate failed for userId='{}' — investigate",
                            userId, attributionEx);
                }
                return;
            }
            throw ex;
        }

        try {
            referralService.attributeCommission(userId, amount, ref);
            log.info("handleDeposit: commission attributed for userId='{}' deposit={} adminRate={}",
                    userId, amount, ADMIN_COMMISSION_RATE);
        } catch (Exception ex) {
            // Commission failure must NEVER roll back the deposit — matches Paystack.
            log.error("handleDeposit: commission attribution failed for userId='{}' — investigate",
                    userId, ex);
        }
    }

    private void handleAdminUpgrade(UUID userId, String ref, BigDecimal amount, String intentId) {
        log.info("handleAdminUpgrade: userId='{}' amount={} ref='{}' intent='{}'",
                userId, amount, ref, intentId);

        if (amount.compareTo(BigDecimal.valueOf(200)) < 0) {
            log.error("handleAdminUpgrade: amount {} < GHS 200 for userId='{}' ref='{}'",
                    amount, userId, ref);
            throw ApiException.badRequest(
                    "Upgrade payment GHS " + amount + " is less than required GHS 200.");
        }

        try {
            userService.upgradeToAdmin(userId, ref);
            log.info("handleAdminUpgrade: userId='{}' promoted to ADMIN with {}% commission ref='{}'",
                    userId,
                    ADMIN_COMMISSION_RATE.multiply(BigDecimal.valueOf(100)).toPlainString(),
                    ref);
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                log.warn("handleAdminUpgrade: duplicate ref='{}' — skipping", ref);
                return;
            }
            throw ex;
        }

        walletService.recordExternalDebit(userId, amount, TxKind.ADMIN_UPGRADE_FEE, ref,
                Map.of("provider", "akwapay", "reference", ref, "intentId", intentId));
        log.info("handleAdminUpgrade: audit tx recorded for userId='{}' ref='{}'", userId, ref);

        adminUpgradeChatService.createUpgradeChat(userId);
        log.info("handleAdminUpgrade: upgrade chat created for userId='{}'", userId);
    }

    // ─── Network resolution ───────────────────────────────────────────────────

    private String resolveNetwork(String requested, String phone) {
        if (requested != null && !requested.isBlank()) {
            var normalized = requested.trim().toUpperCase();
            log.info("resolveNetwork: using client-selected network '{}'", normalized);
            return normalized;
        }

        var detected = detectNetworkFromPhone(phone);
        if (detected.isPresent()) {
            log.info("resolveNetwork: auto-detected network '{}' from phone prefix", detected.get());
            return detected.get();
        }

        log.warn("resolveNetwork: could not resolve a network from phone='{}' and no network was selected",
                phone == null ? "null" : "<redacted>");
        throw ApiException.badRequest(
                "We couldn't tell which network that number is on. Please choose MTN, Telecel, or AirtelTigo.");
    }

    private Optional<String> detectNetworkFromPhone(String phone) {
        if (phone == null || phone.isBlank()) return Optional.empty();

        var digits = phone.replaceAll("[^\\d]", "");

        String local;
        if (digits.startsWith("233") && digits.length() == 12) {
            local = "0" + digits.substring(3);
        } else if (digits.length() == 10 && digits.startsWith("0")) {
            local = digits;
        } else {
            return Optional.empty();
        }

        return Optional.ofNullable(GH_NETWORK_PREFIXES.get(local.substring(0, 3)));
    }

    // ─── AkwaPay API helper ───────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> akwapayCreateIntent(int amountPesewas,
                                                    String reference,
                                                    String email,
                                                    String phone,
                                                    String network,
                                                    String returnUrl,
                                                    Map<String, Object> metadata) {

        // Unique-per-attempt email using plus-addressing so gateway-side
        // customer records never collide across attempts.
        // kojo@gmail.com → kojo+1724449830123@gmail.com
        String syntheticEmail;
        if (email != null && email.contains("@")) {
            int atIdx = email.indexOf("@");
            syntheticEmail = email.substring(0, atIdx)
                    + "+" + System.currentTimeMillis()
                    + email.substring(atIdx);
        } else {
            syntheticEmail = reference.replaceAll("[^a-zA-Z0-9]", "")
                    + System.currentTimeMillis()
                    + "@customers.akwapay.com";
        }

        log.info("akwapayCreateIntent: ref='{}' syntheticEmail='{}'", reference, syntheticEmail);

        var customer = new HashMap<String, Object>();
        customer.put("email", syntheticEmail);
        if (phone != null && !phone.isBlank()) customer.put("phone", phone);

        var body = new HashMap<String, Object>();
        body.put("amount",     amountPesewas);
        body.put("currency",   "GHS");
        body.put("reference",  reference);
        body.put("return_url", returnUrl);
        body.put("metadata",   metadata);
        body.put("customer",   customer);
        body.put("method",     "mobile_money");
        body.put("network",    network.toUpperCase());

        var idempotencyKey = UUID.randomUUID().toString();

        // Resolve fresh on every call: a key saved in the panel minutes
        // ago applies immediately, with no restart.
        var cfg = akwaPaySettings.resolved();

        var result = (Map<String, Object>) webClientBuilder.build()
                .post().uri(cfg.baseUrl() + "/payment_intents")
                .header("Authorization",   "Bearer " + cfg.secretKey())
                .header("Idempotency-Key", idempotencyKey)
                .header("Content-Type",    "application/json")
                .bodyValue(body)
                .retrieve()
                .onStatus(
                        status -> status.isError(),
                        clientResponse -> clientResponse.bodyToMono(String.class)
                                .map(errBody -> {
                                    log.error("AkwaPay API error: status={} ref='{}' body={}",
                                            clientResponse.statusCode(), reference, errBody);

                                    int code = clientResponse.statusCode().value();
                                    // 503 is surfaced too: it is how the API says
                                    // "payments are switched off" (gateway_unavailable,
                                    // with the operator's message in the body) — the
                                    // user should see that message, not a raw failure.
                                    if ((code >= 400 && code < 500) || code == 503) {
                                        String fallback = code == 503
                                                ? "The payment gateway is unavailable right now. Please try again shortly."
                                                : "Payment was rejected. Please check your details and try again.";
                                        String userMessage;
                                        try {
                                            @SuppressWarnings("unchecked")
                                            var parsed = (Map<String, Object>)
                                                    objectMapper.readValue(errBody, Map.class);
                                            @SuppressWarnings("unchecked")
                                            var error = (Map<String, Object>) parsed.get("error");
                                            var msg = error != null ? (String) error.get("message") : null;
                                            userMessage = (msg != null && !msg.isBlank())
                                                    ? msg
                                                    : fallback;
                                        } catch (Exception parseEx) {
                                            userMessage = fallback;
                                        }
                                        return (Throwable) ApiException.badRequest(userMessage);
                                    }

                                    return new RuntimeException(
                                            "AkwaPay returned " + clientResponse.statusCode() + ": " + errBody);
                                })
                )
                .bodyToMono(Map.class)
                .timeout(akwapayCreateTimeout)
                .retryWhen(Retry.max(akwapayRetryAttempts)
                        .filter(ex -> !(ex instanceof RuntimeException) || ex.getCause() != null))
                .onErrorMap(
                        ex -> !(ex instanceof RuntimeException) || ex.getMessage() == null,
                        ex -> {
                            log.error("AkwaPay API unreachable after {} retries", akwapayRetryAttempts, ex);
                            return new RuntimeException("AkwaPay is currently unavailable. Please try again.");
                        }
                )
                .block();

        if (result == null) {
            throw new RuntimeException("AkwaPay returned an empty response.");
        }

        var status = String.valueOf(result.get("status"));
        log.info("akwapayCreateIntent: intent='{}' status='{}' ref='{}'",
                result.get("id"), status, reference);

        if (result.get("error") != null) {
            log.error("akwapayCreateIntent: error on ref='{}' — {}", reference, result.get("error"));
            throw new RuntimeException("AkwaPay error: " + result.get("error"));
        }

        if ("failed".equals(status)) {
            log.error("akwapayCreateIntent: intent created but already failed, ref='{}'", reference);
            throw new RuntimeException("Payment could not be started. Please try again.");
        }

        return result;
    }

    private String nextActionType(Map<String, Object> response) {
        var na = response.get("next_action");
        if (!(na instanceof Map<?, ?> m)) return "none";
        return String.valueOf(m.get("type"));
    }

    // ─── Reference encoding / decoding ────────────────────────────────────────

    private String buildReference(String prefix, UUID userId) {
        var nonce = Long.toHexString(System.nanoTime() & 0xFFFFFFFFL);
        // Hyphens only — Flutterwave rejects underscores in tx_ref.
        return prefix
                + userId.toString().replace("-", "")
                + "-"
                + String.format("%8s", nonce).replace(' ', '0');
    }

    private ParsedRef parseReference(String reference) {
        boolean adminUpgrade;
        if (reference.startsWith(REF_PREFIX_DEPOSIT))      adminUpgrade = false;
        else if (reference.startsWith(REF_PREFIX_ADMIN))   adminUpgrade = true;
        else return null;

        var rest = reference.substring(REF_PREFIX_DEPOSIT.length());
        if (rest.length() < 32) return null;

        var hex = rest.substring(0, 32);
        try {
            var userId = UUID.fromString(
                    hex.substring(0, 8)  + "-" +
                            hex.substring(8, 12) + "-" +
                            hex.substring(12, 16) + "-" +
                            hex.substring(16, 20) + "-" +
                            hex.substring(20, 32));
            return new ParsedRef(userId, adminUpgrade);
        } catch (IllegalArgumentException e) {
            log.warn("parseReference: malformed userId segment in ref='{}'", reference);
            return null;
        }
    }

    private record ParsedRef(UUID userId, boolean adminUpgrade) {}

    // ─── Signature verification ───────────────────────────────────────────────

    private boolean verifySignature(byte[] rawBody, String header) {
        try {
            String t = null, v1 = null;
            for (var part : header.split(",")) {
                var kv = part.trim().split("=", 2);
                if (kv.length != 2) continue;
                if ("t".equals(kv[0]))       t  = kv[1].trim();
                else if ("v1".equals(kv[0])) v1 = kv[1].trim();
            }

            if (t == null || v1 == null) {
                log.warn("AkwaPay webhook: malformed signature header — missing 't' or 'v1' part");
                return false;
            }

            long timestamp;
            try {
                timestamp = Long.parseLong(t);
            } catch (NumberFormatException e) {
                log.warn("AkwaPay webhook: non-numeric timestamp in signature header");
                return false;
            }

            var age = Math.abs(Instant.now().getEpochSecond() - timestamp);
            if (age > SIGNATURE_TOLERANCE_SECONDS) {
                log.warn("AkwaPay webhook: signature timestamp {}s old (tolerance {}s) — replay rejected",
                        age, SIGNATURE_TOLERANCE_SECONDS);
                return false;
            }

            // An empty secret can never validate a signature — fail closed.
            String secret = akwaPaySettings.resolved().webhookSecret();
            if (secret == null || secret.isBlank()) return false;

            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);

            var expected = HexFormat.of().formatHex(mac.doFinal());

            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    v1.getBytes(StandardCharsets.UTF_8));

        } catch (Exception e) {
            log.error("AkwaPay webhook: signature verification threw unexpectedly", e);
            return false;
        }
    }
}