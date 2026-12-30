package com.speedbet.api.payment.kevpay;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.KevPaySettingsCrypto;
import com.speedbet.api.superadmin.KevPaySettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.user.User;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * kevPay direct MoMo push deposits (Ghana GHS only) — full gateway
 * option beside AkwaPay/Velora/OpusTack/FastPay, added 30 Dec 2026.
 *
 * Flow (kevPay API reference): POST /v1/payment_intents (integer
 * pesewas, unique reference, customer phone, method mobile_money,
 * network, Idempotency-Key = our reference) creates the intent,
 * then the server-side direct-checkout calls
 * POST /v1/checkout/{id}/prepare and /momo with the client secret
 * send the MoMo prompt straight to the handset — no hosted page, no
 * redirect, no gateway name user-side. OTP is collected on our page
 * only when next_action is submit_otp, then
 * POST /v1/checkout/{id}/validate. 409 already_submitted means poll,
 * never a second prompt.
 *
 * Confirmation: signed webhook (X-KevPay-Signature HMAC over
 * "{t}.{rawBody}", verified in the controller, idempotent on
 * event.id) plus status polling GET /v1/checkout/{id}?cs= (which
 * re-queries the gateway) and a background reconcile sweep. Money
 * only moves on a verified succeeded with the exact requested
 * amount (merchant_amount / data.amount pesewas) — the webhook body
 * alone never credits without that check.
 *
 * Money rules:
 *  - the customer is credited the FULL requested GHS amount; the
 *    kevPay customer fee is audit only;
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata currency=GHS) — the central hook, so the
 *    first-deposit bonus and withdrawal-gate counting fire exactly
 *    as on every other rail, and replays 409 instead of
 *    double-crediting;
 *  - processing/unknown are PENDING, never failed, never re-charged;
 *  - a FAILED read is NOT terminal: a late verified succeeded still
 *    credits;
 *  - on a timeout the outcome is unknown — the pending row is kept
 *    and the original intent is polled, never re-charged;
 *  - starting a deposit requires kevPay to be the single active
 *    Ghana gateway (409 GATEWAY_INACTIVE otherwise) and the rail
 *    enabled with the secret saved; OTP/status/webhook/reconcile
 *    completion are never blocked by a gateway switch or the enabled
 *    flag, so in-flight money always credits. A pending deposit
 *    never blocks a new one.
 *
 * Provider errors {error:{code,message}} surface the message
 * verbatim. Secrets are never logged or returned.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KevPayService {

    private static final String REF_PREFIX = "cbkp-";
    /** 360 Soccer Betting origin — kevPay was ordered for 360; SA selection is shared. */
    private static final Set<String> KEVPAY_ORIGINS = Set.of("https://360bett.vercel.app");

    private final KevPaySettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final KevPayDepositRepository deposits;
    private final KevPayWebhookEventRepository webhookEvents;
    private final KevPayClient client;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    // ─── Deposit initiation ───────────────────────────────────────────────

    public Map<String, Object> initiateDeposit(User user, HttpServletRequest request,
                                               Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter an amount and phone number.");
        // Scope: stamped crown_bet account, phone-only account (360 /
        // CrownBet by construction — same test the other Ghana rails
        // use), CrownBet origin, or the 360 origin.
        String origin = request == null ? null : request.getHeader("Origin");
        boolean inScope = user.isCrownBet() || user.getEmail() == null
                || MsportOrigin.isCrownBet(request)
                || (origin != null && KEVPAY_ORIGINS.contains(origin.trim().toLowerCase()));
        if (!inScope) {
            throw ApiException.forbidden("KEVPAY_NOT_AVAILABLE",
                    "These deposits are only available on 360 Soccer Betting and CrownBet.");
        }
        // Single-active Ghana gateway: new kevPay deposits are refused
        // (409 GATEWAY_INACTIVE) while another rail is active.
        // OTP/status/webhook completion are never blocked.
        ghanaGateway.requireKevPayActive();

        KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException("Deposits are not configured yet — please try again later.",
                    HttpStatus.SERVICE_UNAVAILABLE, "KEVPAY_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException("Deposits are currently unavailable — please try again later.",
                    HttpStatus.SERVICE_UNAVAILABLE, "KEVPAY_DISABLED");
        }

        BigDecimal amount;
        try {
            amount = KevPaySupport.exactAmount(parseAmount(req.get("amount")));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (amount.compareTo(KevPaySupport.MIN_AMOUNT_GHS) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS 1.00");
        }
        if (amount.compareTo(KevPaySupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS " + KevPaySupport.MAX_AMOUNT_GHS.toPlainString());
        }

        String phoneRaw = firstNonBlank(str(req.get("phone")), str(req.get("phone_number")),
                user.getPhone());
        String phone = KevPaySupport.normaliseGhanaPhone(phoneRaw);
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }
        String networkRaw = firstNonBlank(str(req.get("network")), str(req.get("provider")));
        if (KevPaySupport.networkInvalid(networkRaw)) {
            throw ApiException.badRequest("Choose a valid network: MTN, Telecel or AirtelTigo.");
        }
        String network = KevPaySupport.normaliseNetwork(networkRaw);
        if (network == null) network = KevPaySupport.networkForPhone(phone);
        if (network == null) {
            throw ApiException.badRequest("Choose your mobile network: MTN, Telecel or AirtelTigo.");
        }

        String reference = REF_PREFIX + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        KevPayDeposit deposit = new KevPayDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(amount);
        deposit.setPhone(phone);
        deposit.setNetwork(network);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if a response is lost, the
        // webhook/poll still settles against this row.
        deposits.save(deposit);

        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("phone", phone);
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            customer.put("email", user.getEmail().trim());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", KevPaySupport.toPesewas(amount));
        body.put("currency", "GHS");
        body.put("reference", reference);
        body.put("customer", customer);
        body.put("method", "mobile_money");
        body.put("network", network);
        body.put("metadata", Map.of("reference", reference));

        KevPayClient.Response resp;
        try {
            resp = client.createIntent(cfg.baseUrl(), cfg.secretKey(), body, reference);
        } catch (KevPayClient.TimeoutException e) {
            // Unknown outcome: the intent may exist provider-side.
            // Keep the pending row; webhook/reconcile settle it by
            // reference. NEVER create a second intent for this row.
            log.warn("kevpay initiate: ref='{}' create timed out — outcome unknown",
                    reference);
            return chargeView(deposit, "approve_prompt", true);
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300 || KevPayClient.failed(resp.body())) {
            String message = KevPayClient.errorMessage(resp.body());
            markFailed(deposit, "provider_error_" + resp.status(),
                    message != null ? message
                            : "The deposit was rejected (HTTP " + resp.status() + ").");
            log.warn("kevpay initiate: ref='{}' provider status={} code='{}'",
                    reference, resp.status(), KevPayClient.errorCode(resp.body()));
            throw KevPayClient.providerApiException(
                    resp.status() >= 400 ? resp.status() : 400, message);
        }

        Map<String, Object> data = KevPayClient.data(resp.body());
        String intentId = str(data.get("id"));
        String clientSecret = str(data.get("client_secret"));
        if (intentId == null || clientSecret == null) {
            // No intent handle came back: cannot drive checkout or
            // poll. Keep the row pending for webhook-by-reference.
            log.warn("kevpay initiate: ref='{}' create response missing id/client_secret", reference);
            return chargeView(deposit, "approve_prompt", true);
        }
        deposit.setIntentId(intentId);
        deposit.setClientSecretEncrypted(encryptClientSecret(clientSecret));
        deposit.setProviderStatus(str(data.get("status")));
        deposit.setFeeGhs(KevPaySupport.pesewasToGhs(data.get("fee_charged_to_customer")));
        deposit.setChargedGhs(KevPaySupport.pesewasToGhs(data.get("amount")));
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        // Direct checkout: account check, then send the prompt. Both
        // fall back to the intent's phone/network with an empty body.
        Map<String, Object> checkoutBody = new LinkedHashMap<>();
        checkoutBody.put("phone", phone);
        checkoutBody.put("network", network);
        try {
            KevPayClient.Response prep = client.prepare(
                    cfg.baseUrl(), intentId, clientSecret, checkoutBody);
            if (prep.status() == 410) {
                String message = KevPayClient.errorMessage(prep.body());
                markFailed(deposit, "checkout_expired",
                        message != null ? message : "This payment expired. Please start again.");
                return chargeView(deposit, null, false);
            }
            // prepare never refuses on lookup; a 503 gateway_unavailable
            // is surfaced by /momo below with the provider message.
        } catch (KevPayClient.TimeoutException e) {
            log.warn("kevpay initiate: ref='{}' prepare timed out — sending prompt anyway",
                    reference);
        } catch (ApiException e) {
            log.warn("kevpay initiate: ref='{}' prepare unreachable — sending prompt anyway",
                    reference);
        }

        KevPayClient.Response momo;
        try {
            momo = client.momo(cfg.baseUrl(), intentId, clientSecret, checkoutBody);
        } catch (KevPayClient.TimeoutException e) {
            // The prompt may already be on the phone. Poll, never re-send.
            log.warn("kevpay initiate: ref='{}' momo timed out — outcome unknown, poll settles it",
                    reference);
            deposit.setNextAction("approve_prompt");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            return chargeView(deposit, "approve_prompt", true);
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (momo.status() == 409) {
            // already_submitted: a prompt is already waiting — poll.
            log.info("kevpay initiate: ref='{}' already_submitted — polling", reference);
            deposit.setNextAction("approve_prompt");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            return chargeView(deposit, "approve_prompt", false);
        }
        if (momo.status() < 200 || momo.status() >= 300 || KevPayClient.failed(momo.body())) {
            String message = KevPayClient.errorMessage(momo.body());
            markFailed(deposit, "provider_error_" + momo.status(),
                    message != null ? message
                            : "The deposit was rejected (HTTP " + momo.status() + ").");
            log.warn("kevpay initiate: ref='{}' momo status={} code='{}'",
                    reference, momo.status(), KevPayClient.errorCode(momo.body()));
            throw KevPayClient.providerApiException(
                    momo.status() >= 400 ? momo.status() : 400, message);
        }

        Map<String, Object> momoData = KevPayClient.data(momo.body());
        String providerStatus = firstNonBlank(str(momoData.get("status")),
                deposit.getProviderStatus());
        String nextActionType = KevPaySupport.nextActionType(momoData.get("next_action"));
        String nextAction = "submit_otp".equals(nextActionType)
                ? "submit_otp" : "approve_prompt";
        deposit.setProviderStatus(providerStatus);
        deposit.setNextAction(nextAction);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        log.info("kevpay initiate: ref='{}' status='{}' nextAction='{}' amountGhs={} network={}",
                reference, providerStatus, nextAction, amount, network);

        if ("success".equals(KevPaySupport.mapStatus(providerStatus))) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("kevpay initiate: ref='{}' immediate verify failed: {}",
                        reference, e.getMessage());
            }
            return chargeView(deposit, null, false);
        }
        if ("failed".equals(KevPaySupport.mapStatus(providerStatus))) {
            String message = KevPayClient.errorMessage(momo.body());
            markFailed(deposit, "payment_failed",
                    message != null ? message : "The payment failed. Please try again.");
            return chargeView(deposit, null, false);
        }
        return chargeView(deposit, nextAction, false);
    }

    // ─── OTP (only when kevPay asked submit_otp) ──────────────────────────

    public Map<String, Object> submitOtp(User user, Map<String, Object> req) {
        String reference = req == null ? null : str(req.get("reference"));
        String otp = req == null ? null : str(req.get("otp"));
        if (otp == null) throw ApiException.badRequest("Enter the code sent to your phone.");
        KevPayDeposit deposit = ownedDeposit(user, reference);
        if (deposit.isCredited()) return statusView(deposit);
        String clientSecret = decryptClientSecret(deposit);
        if (deposit.getIntentId() == null || clientSecret == null) {
            throw new ApiException("This payment can no longer take a code — please start again.",
                    HttpStatus.CONFLICT, "KEVPAY_OTP_UNAVAILABLE");
        }
        KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null) {
            throw new ApiException("Deposits are unavailable right now. Please try again shortly.",
                    HttpStatus.SERVICE_UNAVAILABLE, "KEVPAY_NOT_CONFIGURED");
        }
        KevPayClient.Response resp;
        try {
            resp = client.validateOtp(cfg.baseUrl(), deposit.getIntentId(), clientSecret, otp);
        } catch (KevPayClient.TimeoutException e) {
            // Unknown: the prompt may now be out. Poll, never re-submit blindly.
            deposit.setNextAction("approve_prompt");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            return chargeView(deposit, "approve_prompt", true);
        }
        if (resp.status() == 409) {
            deposit.setNextAction("approve_prompt");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            return chargeView(deposit, "approve_prompt", false);
        }
        if (resp.status() < 200 || resp.status() >= 300 || KevPayClient.failed(resp.body())) {
            // Wrong code answers 402 otp_invalid — message verbatim,
            // deposit stays pending so the customer can re-enter.
            String message = KevPayClient.errorMessage(resp.body());
            log.warn("kevpay otp: ref='{}' status={} code='{}'",
                    reference, resp.status(), KevPayClient.errorCode(resp.body()));
            throw KevPayClient.providerApiException(
                    resp.status() >= 400 ? resp.status() : 400, message);
        }
        Map<String, Object> data = KevPayClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus != null) deposit.setProviderStatus(providerStatus);
        deposit.setNextAction("approve_prompt");
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
        if ("success".equals(KevPaySupport.mapStatus(providerStatus))) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("kevpay otp: ref='{}' immediate verify failed: {}",
                        reference, e.getMessage());
            }
            return chargeView(deposit, null, false);
        }
        return chargeView(deposit, "approve_prompt", false);
    }

    // ─── Status poll (re-queries the gateway via kevPay) ──────────────────

    public Map<String, Object> status(User user, String reference) {
        KevPayDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()) {
            KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && deposit.getIntentId() != null) {
                try {
                    verifyAndReconcile(cfg, deposit);
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("kevpay status: ref='{}' verify failed: {}",
                            reference, e.getMessage());
                }
            }
        }
        return statusView(deposit);
    }

    // ─── Background reconcile (stuck-pending safety net) ──────────────────

    /**
     * A pending deposit must never strand the customer. The UI may be
     * dismissed and a new deposit started while this row is still
     * pending, so the server keeps polling recent uncredited rows on
     * its own — provider success credits exactly once (WalletService
     * dedupe), terminal failure is recorded, processing/unknown stay
     * pending, and rows older than 24h stop being polled. Bounded per
     * run. Runs regardless of the active gateway / enabled flag:
     * in-flight money always credits.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    public void reconcilePendingDeposits() {
        KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) return;
        List<KevPayDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "failed"),
                    Instant.now().minus(Duration.ofHours(24)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("kevpay reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        for (KevPayDeposit deposit : rows) {
            if (deposit.getIntentId() == null) continue;
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("kevpay reconcile: ref='{}' verify failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (!rows.isEmpty()) {
            log.info("kevpay reconcile: checked {} uncredited deposit(s)", rows.size());
        }
    }

    // ─── Webhook (signature already verified by the controller) ───────────

    /**
     * Handle a signature-verified webhook event. Idempotent on
     * event.id. The body only identifies the payment — credit
     * requires the checkout status read confirming succeeded with
     * the exact requested amount. Returns normally for every
     * handled/ignored outcome (the controller answers 200); throws
     * only when verification itself could not be completed, so
     * kevPay retries.
     */
    public void handleWebhook(Map<String, Object> event) {
        String eventId = str(event.get("id"));
        String type = str(event.get("type"));
        Map<String, Object> data = KevPayClient.data(event);
        String reference = str(data.get("reference"));
        String intentId = str(data.get("intent_id"));

        if (eventId != null && webhookEvents.existsById(eventId)) {
            log.info("kevpay webhook: event='{}' already processed — ignored", eventId);
            return;
        }

        KevPayDeposit deposit = null;
        if (reference != null) deposit = deposits.findById(reference).orElse(null);
        if (deposit == null && intentId != null) {
            deposit = deposits.findByIntentId(intentId).orElse(null);
        }
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so kevPay stops
            // retrying an event we can never settle.
            log.warn("kevpay webhook: unknown reference='{}' intent='{}' — ignored",
                    reference, intentId);
            recordEvent(eventId, type, reference);
            return;
        }
        if (deposit.isCredited()) {
            log.info("kevpay webhook: ref='{}' already credited — ignored",
                    deposit.getReference());
            recordEvent(eventId, type, deposit.getReference());
            return;
        }

        KevPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null) {
            throw new IllegalStateException("kevPay settings unreadable — webhook cannot be verified.");
        }
        log.info("kevpay webhook: ref='{}' type='{}' — verifying with provider",
                deposit.getReference(), type);

        if (deposit.getIntentId() != null && decryptClientSecret(deposit) != null) {
            verifyAndReconcile(cfg, deposit);
            if (!deposit.isCredited()
                    && ("payment_intent.succeeded".equals(type)
                        || "succeeded".equalsIgnoreCase(str(data.get("status"))))) {
                // Checkout read did not settle it (e.g. no status in
                // the body): the signed event carries reference +
                // exact amount, so credit on that with the same
                // exact-amount check.
                creditIfMatches(deposit, data, true);
                deposit.setUpdatedAt(Instant.now());
                deposits.save(deposit);
            }
        } else if ("payment_intent.succeeded".equals(type)
                || "succeeded".equalsIgnoreCase(str(data.get("status")))) {
            // No checkout handle stored (create response was lost):
            // the signed event itself carries reference + amount +
            // currency, signature-verified — credit on that, with
            // the exact-amount check inside creditIfMatches.
            creditIfMatches(deposit, data, true);
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
        } else if ("payment_intent.failed".equals(type)) {
            if (!deposit.isCredited()) {
                deposit.setStatus("failed");
                deposit.setProviderStatus("failed");
                deposit.setFailureCode("payment_failed");
                deposit.setFailureMessage("The payment failed. Please try again.");
                deposit.setUpdatedAt(Instant.now());
                deposits.save(deposit);
            }
        }
        recordEvent(eventId, type, deposit.getReference());
    }

    private void recordEvent(String eventId, String type, String reference) {
        if (eventId == null) return;
        try {
            KevPayWebhookEvent row = new KevPayWebhookEvent();
            row.setEventId(eventId);
            row.setEventType(type);
            row.setReference(reference);
            row.setReceivedAt(Instant.now());
            webhookEvents.save(row);
        } catch (Exception e) {
            // Racing duplicate delivery: the other copy recorded it.
            log.warn("kevpay webhook: event='{}' record failed: {}", eventId, e.getMessage());
        }
    }

    // ─── Verify / credit ──────────────────────────────────────────────────

    /**
     * GET /v1/checkout/{id}?cs= and apply the result. The read
     * re-queries the gateway provider-side, so this is provider
     * truth, not a stale local read. Throws ApiException only when
     * the read could not be completed (timeout/unreachable/5xx) so
     * callers can choose retry vs local state; a definitive provider
     * answer never throws.
     */
    private void verifyAndReconcile(KevPaySettingsService.Resolved cfg, KevPayDeposit deposit) {
        String clientSecret = decryptClientSecret(deposit);
        if (deposit.getIntentId() == null || clientSecret == null) return;
        KevPayClient.Response resp;
        try {
            resp = client.checkoutStatus(cfg.baseUrl(), deposit.getIntentId(), clientSecret);
        } catch (KevPayClient.TimeoutException e) {
            throw new ApiException("Deposit check timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "KEVPAY_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            log.warn("kevpay verify: ref='{}' not found provider-side — keeping local status='{}'",
                    deposit.getReference(), deposit.getStatus());
            return;
        }
        if (KevPayClient.failed(resp.body())) {
            log.warn("kevpay verify: ref='{}' provider error status={} code='{}'",
                    deposit.getReference(), resp.status(), KevPayClient.errorCode(resp.body()));
            if (resp.status() >= 500) {
                throw KevPayClient.providerApiException(resp.status(),
                        KevPayClient.errorMessage(resp.body()));
            }
            return;
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            log.warn("kevpay verify: ref='{}' provider status={}",
                    deposit.getReference(), resp.status());
            throw KevPayClient.providerApiException(resp.status(),
                    KevPayClient.errorMessage(resp.body()));
        }

        Map<String, Object> data = KevPayClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus == null) {
            log.warn("kevpay verify: ref='{}' response has no status — keeping local state",
                    deposit.getReference());
            return;
        }
        String previousStatus = deposit.getStatus();
        deposit.setProviderStatus(providerStatus);
        String mapped = KevPaySupport.mapStatus(providerStatus);
        if (!mapped.equals(previousStatus)) {
            log.info("kevpay verify: ref='{}' status {} -> {} (provider='{}')",
                    deposit.getReference(), previousStatus, mapped, providerStatus);
        }

        switch (mapped) {
            case "success" -> creditIfMatches(deposit, data, false);
            case "failed" -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("failed");
                    deposit.setFailureCode("payment_failed");
                    deposit.setFailureMessage(firstNonBlank(
                            KevPayClient.errorMessage(data),
                            KevPayClient.errorMessage(resp.body()),
                            "The payment failed. Please try again."));
                }
            }
            default -> {
                // created / requires_action / processing / unknown:
                // pending — never failed, never re-charged.
                if (!deposit.isCredited()) {
                    deposit.setStatus("pending");
                    deposit.setFailureCode(null);
                    deposit.setFailureMessage(null);
                    String nextActionType = KevPaySupport.nextActionType(data.get("next_action"));
                    if ("submit_otp".equals(nextActionType)) {
                        deposit.setNextAction("submit_otp");
                    } else if (deposit.getNextAction() == null) {
                        deposit.setNextAction("approve_prompt");
                    }
                }
            }
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /**
     * Credit the FULL requested amount exactly once, after checking
     * the verified amount against the record: merchant_amount (the
     * requested figure) on checkout reads, data.amount on webhook
     * events — both integer pesewas — and currency GHS when sent. A
     * mismatch never credits. Works from any prior state (incl.
     * failed — late confirmation). Customer fee / grossed total are
     * audit only.
     */
    private void creditIfMatches(KevPayDeposit deposit, Map<String, Object> data,
                                 boolean webhookEvent) {
        if (deposit.isCredited()) {
            deposit.setStatus("success");
            return;
        }
        String currency = str(data.get("currency"));
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) {
            log.error("kevpay credit refused: currency='{}' ref='{}'",
                    currency, deposit.getReference());
            deposit.setStatus("failed");
            deposit.setFailureCode("currency_mismatch");
            deposit.setFailureMessage("Provider currency did not match the deposit — manual review required.");
            return;
        }
        Object amountPesewas = webhookEvent
                ? data.get("amount")
                : firstNonNull(data.get("merchant_amount"), data.get("amount_minor"));
        if (!KevPaySupport.amountMatchesAny(amountPesewas, deposit.getAmountGhs())) {
            log.error("kevpay credit refused: amount mismatch ref='{}' recordedGhs={} providerPesewas='{}'",
                    deposit.getReference(), deposit.getAmountGhs(), amountPesewas);
            deposit.setStatus("failed");
            deposit.setFailureCode("amount_mismatch");
            deposit.setFailureMessage("Provider amount did not match the deposit — manual review required.");
            return;
        }

        BigDecimal fee = KevPaySupport.pesewasToGhs(firstNonNull(
                data.get("fee_charged_to_customer"), data.get("customer_fee")));
        if (fee != null) deposit.setFeeGhs(fee);
        BigDecimal charged = KevPaySupport.pesewasToGhs(firstNonNull(
                data.get("amount_charged"), webhookEvent ? null : data.get("amount")));
        if (charged != null) deposit.setChargedGhs(charged);

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "kevpay");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", "GHS");
        metadata.put("phone", deposit.getPhone() == null ? "" : deposit.getPhone());
        metadata.put("network", deposit.getNetwork() == null ? "" : deposit.getNetwork());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("kevpay credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("kevpay credit: ref='{}' already processed — skipping", deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("success");
        deposit.setProviderStatus("succeeded");
        deposit.setNextAction(null);
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);

        // Referral commission, same as the other Ghana MoMo deposit
        // paths: idempotent per reference, failures never roll back
        // the credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), deposit.getAmountGhs(), deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("kevpay credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private String encryptClientSecret(String clientSecret) {
        try {
            return KevPaySettingsCrypto.encrypt(jwtSecret, clientSecret);
        } catch (Exception e) {
            // No usable JWT secret: the intent still settles via the
            // signed webhook by reference; polling just cannot run.
            log.warn("kevpay: client secret not stored (no usable JWT secret) — webhook settles");
            return null;
        }
    }

    private String decryptClientSecret(KevPayDeposit deposit) {
        String stored = deposit.getClientSecretEncrypted();
        if (stored == null || stored.isBlank()) return null;
        try {
            return KevPaySettingsCrypto.decrypt(jwtSecret, stored);
        } catch (Exception e) {
            log.warn("kevpay: client secret undecryptable ref='{}'", deposit.getReference());
            return null;
        }
    }

    private KevPayDeposit ownedDeposit(User user, String reference) {
        KevPayDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(KevPayDeposit deposit, String code, String message) {
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Contract view for initiate/otp: {reference, status, nextAction}. */
    private Map<String, Object> chargeView(KevPayDeposit deposit, String nextAction,
                                           boolean unknownOutcome) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("nextAction", nextAction);
        if (unknownOutcome) view.put("unknownOutcome", true);
        if (deposit.getFailureMessage() != null) {
            view.put("failureMessage", deposit.getFailureMessage());
            view.put("message", deposit.getFailureMessage());
        }
        return view;
    }

    /** Contract view for status: {reference, status, credited, amount, failureMessage, nextAction}. */
    private Map<String, Object> statusView(KevPayDeposit deposit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("credited", deposit.isCredited());
        view.put("amount", deposit.getAmountGhs());
        view.put("failureMessage", deposit.getFailureMessage());
        view.put("message", deposit.getFailureMessage());
        view.put("nextAction", "pending".equals(deposit.getStatus())
                ? (deposit.getNextAction() != null ? deposit.getNextAction() : "approve_prompt")
                : null);
        view.put("providerStatus", deposit.getProviderStatus());
        if (deposit.getFailureCode() != null) view.put("failureCode", deposit.getFailureCode());
        return view;
    }

    private static BigDecimal parseAmount(Object raw) {
        if (raw == null) throw ApiException.badRequest("Enter an amount.");
        try {
            return new BigDecimal(raw.toString().trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }
    }

    private static String str(Object value) {
        if (value == null) return null;
        String s = value.toString().trim();
        return s.isBlank() ? null : s;
    }

    private static Object firstNonNull(Object... values) {
        for (Object value : values) {
            if (value != null) return value;
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }
}
