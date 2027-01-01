package com.speedbet.api.payment.payteller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.PayTellerSettingsCrypto;
import com.speedbet.api.superadmin.PayTellerSettingsService;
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
import java.util.UUID;

/**
 * PayTeller direct MoMo deposits (Ghana GHS only) — full gateway
 * option beside AkwaPay/Velora/One Wallet/OpusTack/FastPay/kevPay.
 *
 * Flow: POST /payments with checkout_mode "direct" returns private
 * direct status/pay/sms URLs instead of a checkout link. We GET the
 * status URL for the momo_quote and show principal + provider fee +
 * total on OUR deposit page; only after the customer confirms do we
 * POST the pay URL exactly once (atomic quoted -> submitting claim),
 * which sends the prompt to their phone. An SMS code step is taken
 * on our page only when the direct status says moolre_code_required.
 * No hosted page, no redirect, no provider name user-side — the
 * private URLs are stored AES-encrypted, called server-side only,
 * never logged and never returned.
 *
 * Confirmation: signed webhook (X-Payteller-Signature HMAC over
 * "{t}.{rawBody}", verified in the controller, idempotent on
 * event.id, re-verified by GET /payments/{reference} before credit)
 * plus status polling (direct status for the code flag, then
 * GET /payments/verify/{id} as the credit authority) and a
 * background reconcile sweep. Money only moves on a verified
 * successful with the exact requested amount + currency GHS +
 * reference — a webhook body alone never credits.
 *
 * Money rules:
 *  - the customer is credited the FULL requested GHS amount; the
 *    quote provider fee is shown on top before confirming and any
 *    merchant-side charge is absorbed, never deducted from credit;
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata provider=payteller) — the central hook, so
 *    the first-deposit bonus and withdrawal-gate counting fire
 *    exactly as on every other rail, and replays 409 instead of
 *    double-crediting;
 *  - processing/unknown are PENDING, never failed, never re-charged;
 *  - a FAILED read is NOT terminal: a late verified successful still
 *    credits;
 *  - on a timeout/5xx after the pay POST the outcome is unknown —
 *    the row parks in submitted and polling settles it, never a
 *    second prompt; an explicit 4xx refusal closes the row;
 *  - starting a deposit requires PayTeller to be the single active
 *    Ghana gateway (409 GATEWAY_INACTIVE otherwise) and the rail
 *    enabled with credentials saved; confirm/code/cancel/status/
 *    webhook/reconcile completion are never blocked by a gateway
 *    switch or the enabled flag, so in-flight money always credits.
 *    A pending deposit never blocks a new one.
 *
 * Provider errors surface scrubbed ("Mobile money", never the
 * provider name); merchant-account-limit refusals (423 / receiving
 * limit / face verification) become a clean 503 temporary-
 * unavailable message with the provider wording logged server-side
 * only. Secrets and private URLs are never logged or returned.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayTellerService {

    private static final String REF_PREFIX = "cbpt-";

    private final PayTellerSettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final PayTellerDepositRepository deposits;
    private final PayTellerWebhookEventRepository webhookEvents;
    private final PayTellerClient client;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;
    private final ObjectMapper objectMapper;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    // ─── Deposit initiation (create direct payment + quote) ─────────────

    public Map<String, Object> initiateDeposit(User user, HttpServletRequest request,
                                               Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter an amount and phone number.");
        // Scope: stamped crown_bet account, phone-only account (360 /
        // CrownBet by construction — same test the other Ghana rails
        // use), CrownBet origin, or a 360 Soccer Betting origin.
        boolean inScope = user.isCrownBet() || user.getEmail() == null
                || MsportOrigin.isCrownBet(request)
                || MsportOrigin.is360(request);
        if (!inScope) {
            throw ApiException.forbidden("PAYTELLER_NOT_AVAILABLE",
                    "These deposits are only available on 360 Soccer Betting and CrownBet.");
        }
        // Single-active Ghana gateway: new PayTeller deposits are
        // refused (409 GATEWAY_INACTIVE) while another rail is active.
        // Confirm/code/status/webhook completion are never blocked.
        ghanaGateway.requirePayTellerActive();

        PayTellerSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) {
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_DISABLED");
        }

        BigDecimal amount;
        try {
            amount = PayTellerSupport.exactAmount(parseAmount(req.get("amount")));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (amount.compareTo(PayTellerSupport.MIN_AMOUNT_GHS) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS 1.00");
        }
        if (amount.compareTo(PayTellerSupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS "
                            + PayTellerSupport.MAX_AMOUNT_GHS.toPlainString());
        }

        String phoneRaw = firstNonBlank(str(req.get("phone")), str(req.get("phone_number")),
                user.getPhone());
        String phone = PayTellerSupport.normaliseGhanaPhone(phoneRaw);
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }
        String networkRaw = firstNonBlank(str(req.get("network")), str(req.get("provider")));
        if (PayTellerSupport.networkInvalid(networkRaw)) {
            throw ApiException.badRequest("Choose a valid network: MTN, Telecel or AirtelTigo.");
        }
        String method = PayTellerSupport.mapDirectMethod(networkRaw);
        if (method == null) method = PayTellerSupport.methodForPhone(phone);
        if (method == null) {
            throw ApiException.badRequest("Choose your mobile network: MTN, Telecel or AirtelTigo.");
        }

        // The provider requires a customer email: the account email
        // when valid, else a phone-derived internal address (360 /
        // CrownBet accounts are phone-only by construction).
        String email = PayTellerSupport.validEmail(user.getEmail())
                ? user.getEmail().trim()
                : phone + "@360soccerbetting.win";

        String reference = REF_PREFIX + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        PayTellerDeposit deposit = new PayTellerDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(amount);
        deposit.setPhone(phone);
        deposit.setNetwork(method);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if a response is lost, the
        // webhook/poll still settles against this row by reference.
        deposits.save(deposit);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", PayTellerSupport.amountString(amount));
        body.put("currency", "GHS");
        body.put("reference", reference);
        body.put("customer_email", email);
        body.put("description", "Mobile money deposit");
        body.put("checkout_mode", "direct");

        PayTellerClient.Response resp;
        try {
            resp = client.createPayment(cfg.baseUrl(), cfg.credentials(), body);
        } catch (PayTellerClient.TimeoutException e) {
            // Unknown outcome: the payment may exist provider-side.
            // Keep the pending row; webhook/reconcile settle it by
            // reference. NEVER create a second payment for this row.
            log.warn("payteller initiate: ref='{}' create timed out — outcome unknown",
                    reference);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300 || PayTellerClient.failed(resp.body())) {
            String message = PayTellerClient.errorMessage(resp.body());
            markFailed(deposit, failureCode(resp), scrubbedOrGeneric(resp, message));
            log.warn("payteller initiate: ref='{}' provider status={} code='{}' message='{}'",
                    reference, resp.status(), PayTellerClient.errorCode(resp.body()), message);
            throw mapProviderError(resp.status() >= 400 ? resp.status() : 400, message);
        }

        Map<String, Object> data = PayTellerClient.data(resp.body());
        String providerPaymentId = str(data.get("id"));
        Map<String, Object> direct = directUrls(data);
        String statusUrl = str(firstNonNull(direct.get("status_url"), direct.get("statusUrl")));
        String payUrl = str(firstNonNull(direct.get("pay_url"), direct.get("payUrl")));
        String smsUrl = str(firstNonNull(direct.get("sms_url"), direct.get("smsUrl")));
        if (providerPaymentId == null
                || !PayTellerSupport.directUrlValid(statusUrl)
                || !PayTellerSupport.directUrlValid(payUrl)
                || !PayTellerSupport.directUrlValid(smsUrl)) {
            // No usable direct session came back: no prompt can be
            // sent, so close the row instead of stranding it.
            log.warn("payteller initiate: ref='{}' create response missing id/direct urls",
                    reference);
            markFailed(deposit, "direct_session_unavailable",
                    PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }
        deposit.setProviderPaymentId(providerPaymentId);
        deposit.setProviderStatus(str(data.get("status")));
        try {
            deposit.setDirectStatusUrlEncrypted(
                    PayTellerSettingsCrypto.encrypt(jwtSecret, statusUrl));
            deposit.setDirectPayUrlEncrypted(
                    PayTellerSettingsCrypto.encrypt(jwtSecret, payUrl));
            deposit.setDirectSmsUrlEncrypted(
                    PayTellerSettingsCrypto.encrypt(jwtSecret, smsUrl));
        } catch (Exception e) {
            // Private URLs must never sit in plaintext: without a
            // usable JWT secret there is no safe session to confirm.
            // No prompt has been sent, so failing the row is safe.
            log.warn("payteller initiate: ref='{}' direct urls not storable "
                    + "(no usable JWT secret)", reference);
            markFailed(deposit, "direct_session_unavailable",
                    PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        // Quote first: the customer approves principal + fee + total
        // on our page before any prompt is sent.
        PayTellerClient.Response quoteResp;
        try {
            quoteResp = client.getDirectStatus(statusUrl);
        } catch (PayTellerClient.TimeoutException e) {
            log.warn("payteller initiate: ref='{}' quote fetch timed out", reference);
            markFailed(deposit, "quote_unavailable", PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }
        if (quoteResp.status() < 200 || quoteResp.status() >= 300
                || PayTellerClient.failed(quoteResp.body())) {
            String message = PayTellerClient.errorMessage(quoteResp.body());
            markFailed(deposit, failureCode(quoteResp), scrubbedOrGeneric(quoteResp, message));
            log.warn("payteller initiate: ref='{}' quote status={} code='{}' message='{}'",
                    reference, quoteResp.status(),
                    PayTellerClient.errorCode(quoteResp.body()), message);
            throw mapProviderError(
                    quoteResp.status() >= 400 ? quoteResp.status() : 400, message);
        }

        PayTellerSupport.Quote quote = PayTellerSupport.parseQuote(quoteResp.body());
        if (!quote.available()) {
            markFailed(deposit, "quote_unavailable", PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }
        if (quote.networks() != null && !quote.networks().isEmpty()
                && !quote.networks().contains(method)) {
            markFailed(deposit, "network_unavailable",
                    "That network is not available for mobile money deposits right now.");
            throw ApiException.badRequest(
                    "That network is not available for mobile money deposits right now.");
        }
        if (quote.principal() == null || quote.principal().compareTo(amount) != 0
                || quote.total() == null
                || quote.total().compareTo(quote.principal()) < 0
                || (quote.providerFee() != null && quote.providerFee().signum() < 0)) {
            // The quote must be for exactly the requested amount —
            // never show or authorise a different figure.
            log.warn("payteller initiate: ref='{}' quote mismatch principal={} total={} amount={}",
                    reference, quote.principal(), quote.total(), amount);
            markFailed(deposit, "quote_mismatch", PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }

        deposit.setQuotePrincipal(quote.principal());
        deposit.setQuoteFee(quote.providerFee());
        deposit.setQuoteTotal(quote.total());
        deposit.setQuotePolicy(encodePolicy(quote.policy()));
        deposit.setState("quoted");
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        log.info("payteller initiate: ref='{}' quoted principal={} fee={} total={} network={}",
                reference, quote.principal(), quote.providerFee(), quote.total(), method);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", reference);
        view.put("status", deposit.getStatus());
        view.put("state", deposit.getState());
        view.put("nextAction", "confirm_direct");
        view.put("amount", amount);
        view.put("network", method);
        view.put("quote", quoteView(deposit, quote.networks()));
        return view;
    }

    // ─── Confirm (submit the prompt exactly once) ───────────────────────

    public Map<String, Object> confirmDeposit(User user, Map<String, Object> req) {
        String reference = req == null ? null : str(req.get("reference"));
        PayTellerDeposit deposit = ownedDeposit(user, reference);
        if (deposit.isCredited()) return statusView(deposit);
        String state = deposit.getState();
        if ("submitting".equals(state) || "submitted".equals(state)
                || "code_required".equals(state)) {
            // Already submitted: poll only, never resubmit.
            safeRefresh(deposit);
            return statusView(deposit);
        }
        if (!"quoted".equals(state)) {
            throw new ApiException(
                    "This deposit can no longer be confirmed. Start a new deposit.",
                    HttpStatus.CONFLICT, "PAYTELLER_NOT_CONFIRMABLE");
        }

        // The conditional UPDATE is the once-guard: only the caller
        // that flips quoted -> submitting may POST the pay URL.
        int claimed = deposits.claimForSubmit(reference, Instant.now());
        if (claimed == 0) {
            PayTellerDeposit current = deposits.findById(reference).orElse(deposit);
            String currentState = current.getState();
            if ("submitting".equals(currentState) || "submitted".equals(currentState)
                    || "code_required".equals(currentState)) {
                safeRefresh(current);
                return statusView(current);
            }
            throw new ApiException(
                    "This deposit can no longer be confirmed. Start a new deposit.",
                    HttpStatus.CONFLICT, "PAYTELLER_NOT_CONFIRMABLE");
        }
        deposit.setState("submitting");

        String payUrl = decryptUrl(deposit.getDirectPayUrlEncrypted(), reference);
        String method = PayTellerSupport.mapDirectMethod(deposit.getNetwork());
        if (payUrl == null || method == null || deposit.getQuoteTotal() == null) {
            // No usable session: no prompt was sent, close the row.
            log.warn("payteller confirm: ref='{}' session unusable after claim", reference);
            markFailed(deposit, "direct_session_unavailable",
                    PayTellerSupport.UNAVAILABLE_MESSAGE);
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }

        PayTellerClient.Response resp;
        try {
            resp = client.submitDirectPayment(payUrl, method, deposit.getPhone(),
                    decodePolicy(deposit.getQuotePolicy()), deposit.getQuoteTotal());
        } catch (PayTellerClient.TimeoutException e) {
            // The prompt may already be on its way. Never submit
            // another charge — park in submitted and let polling
            // resolve it.
            log.warn("payteller confirm: ref='{}' pay submit timed out — "
                    + "parked submitted, polling, never resubmit", reference);
            parkSubmitted(deposit);
            safeRefresh(deposit);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        } catch (ApiException e) {
            // Reachability failure: outcome unknown, same parking.
            log.warn("payteller confirm: ref='{}' pay submit unreachable — "
                    + "parked submitted, polling, never resubmit", reference);
            parkSubmitted(deposit);
            safeRefresh(deposit);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        }

        if (resp.status() >= 400 && resp.status() < 500) {
            // Explicit provider refusal: no prompt was sent, close
            // the row. Merchant-limit refusals map to the clean 503.
            String message = PayTellerClient.errorMessage(resp.body());
            markFailed(deposit, failureCode(resp), scrubbedOrGeneric(resp, message));
            log.warn("payteller confirm: ref='{}' pay refused status={} code='{}' message='{}'",
                    reference, resp.status(), PayTellerClient.errorCode(resp.body()), message);
            throw mapProviderError(resp.status(), message);
        }
        if (resp.status() < 200 || resp.status() >= 300 || PayTellerClient.failed(resp.body())) {
            // 5xx / malformed success: outcome unknown — park and poll.
            log.warn("payteller confirm: ref='{}' pay submit status={} — "
                    + "parked submitted, polling, never resubmit", reference, resp.status());
            parkSubmitted(deposit);
            safeRefresh(deposit);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        }

        Map<String, Object> data = PayTellerClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus != null) deposit.setProviderStatus(providerStatus);
        parkSubmitted(deposit);
        log.info("payteller confirm: ref='{}' submitted providerStatus='{}'",
                reference, providerStatus);
        safeRefresh(deposit);
        return statusView(deposit);
    }

    private void parkSubmitted(PayTellerDeposit deposit) {
        if (!deposit.isCredited() && !"failed".equals(deposit.getStatus())) {
            deposit.setState("submitted");
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    // ─── SMS code (only when the direct status asks for it) ─────────────

    public Map<String, Object> submitCode(User user, Map<String, Object> req) {
        String reference = req == null ? null : str(req.get("reference"));
        String code = req == null ? null
                : firstNonBlank(str(req.get("code")), str(req.get("otp")),
                        str(req.get("smsCode")));
        if (code == null || !code.matches("\\d{4,8}")) {
            throw ApiException.badRequest("Enter the verification code sent to your phone.");
        }
        PayTellerDeposit deposit = ownedDeposit(user, reference);
        if (deposit.isCredited()) return statusView(deposit);
        String state = deposit.getState();
        if (!"submitted".equals(state) && !"code_required".equals(state)) {
            throw new ApiException("This deposit is not waiting for a verification code.",
                    HttpStatus.CONFLICT, "PAYTELLER_CODE_NOT_REQUIRED");
        }
        String smsUrl = decryptUrl(deposit.getDirectSmsUrlEncrypted(), reference);
        if (smsUrl == null) {
            throw new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
        }

        PayTellerClient.Response resp;
        try {
            // The code is forwarded once and never stored or logged.
            resp = client.submitDirectSmsCode(smsUrl, code);
        } catch (PayTellerClient.TimeoutException e) {
            log.warn("payteller code: ref='{}' code submit timed out — polling", reference);
            deposit.setState("submitted");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            safeRefresh(deposit);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        }
        if (resp.status() < 200 || resp.status() >= 300 || PayTellerClient.failed(resp.body())) {
            // Wrong/expired code: deposit stays code_required so the
            // customer can re-enter; message scrubbed user-side.
            String message = PayTellerClient.errorMessage(resp.body());
            log.warn("payteller code: ref='{}' code refused status={} code='{}' message='{}'",
                    reference, resp.status(), PayTellerClient.errorCode(resp.body()), message);
            throw mapProviderError(resp.status() >= 400 ? resp.status() : 400, message);
        }
        deposit.setState("submitted");
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
        safeRefresh(deposit);
        return statusView(deposit);
    }

    // ─── Cancel (quoted only — no prompt sent yet) ──────────────────────

    public Map<String, Object> cancelDeposit(User user, Map<String, Object> req) {
        String reference = req == null ? null : str(req.get("reference"));
        PayTellerDeposit deposit = ownedDeposit(user, reference);
        if (deposit.isCredited()) return statusView(deposit);
        int cancelled = deposits.cancelIfQuoted(reference, Instant.now());
        PayTellerDeposit current = deposits.findById(reference).orElse(deposit);
        if (cancelled == 1) {
            log.info("payteller cancel: ref='{}' cancelled before confirm", reference);
        }
        // Already submitted/terminal: return the true current state —
        // a sent prompt cannot be cancelled from here.
        return statusView(current);
    }

    // ─── Status poll ────────────────────────────────────────────────────

    public Map<String, Object> status(User user, String reference) {
        PayTellerDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()) {
            String state = deposit.getState();
            // Quoted rows have no prompt out yet — nothing to settle;
            // cancelled rows never will. Everything else re-queries
            // the provider (code flag + verify-credit).
            if (!"quoted".equals(state) && !"cancelled".equals(state)
                    && !"completed".equals(state)) {
                safeRefresh(deposit);
            }
        }
        return statusView(deposit);
    }

    /** Refresh that never throws: a poll returns local state on provider hiccups. */
    private void safeRefresh(PayTellerDeposit deposit) {
        try {
            verifyAndReconcile(deposit);
        } catch (Exception e) {
            log.warn("payteller status: ref='{}' verify failed: {}",
                    deposit.getReference(), e.getMessage());
        }
    }

    // ─── Background reconcile (stuck-pending safety net) ──────────────────

    /**
     * A pending deposit must never strand the customer. The UI may be
     * dismissed and a new deposit started while this row is still
     * pending, so the server keeps polling recent uncredited rows on
     * its own — provider success credits exactly once (WalletService
     * dedupe), terminal failure is recorded, processing stays
     * pending, and rows older than 24h stop being polled. Quoted
     * (no prompt sent) and cancelled rows are skipped. Bounded per
     * run. Runs regardless of the active gateway / enabled flag:
     * in-flight money always credits.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    public void reconcilePendingDeposits() {
        PayTellerSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) return;
        List<PayTellerDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "failed"),
                    Instant.now().minus(Duration.ofHours(24)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("payteller reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        int checked = 0;
        for (PayTellerDeposit deposit : rows) {
            String state = deposit.getState();
            if ("quoted".equals(state) || "cancelled".equals(state)
                    || "completed".equals(state)
                    || "verification_mismatch".equals(deposit.getFailureCode())) {
                continue;
            }
            checked++;
            try {
                verifyAndReconcile(deposit);
            } catch (Exception e) {
                log.warn("payteller reconcile: ref='{}' verify failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (checked > 0) {
            log.info("payteller reconcile: checked {} uncredited deposit(s)", checked);
        }
    }

    // ─── Webhook (signature already verified by the controller) ───────────

    /**
     * Handle a signature-verified webhook event
     * (payment.successful / payment.failed). Idempotent on event.id.
     * The body only identifies the payment — credit requires the
     * authenticated GET /payments/{reference} re-verify confirming
     * successful with the exact amount + currency + reference.
     * Returns normally for every handled/ignored outcome (the
     * controller answers 200); throws only when verification itself
     * could not be completed, so the provider retries — the event is
     * recorded only after successful handling, so a retry
     * reprocesses instead of deduping away.
     */
    public void handleWebhook(Map<String, Object> event) {
        String eventId = str(event.get("id"));
        String type = str(event.get("type"));
        if (eventId == null) {
            throw new IllegalArgumentException("Missing webhook event id");
        }
        if (webhookEvents.existsById(eventId)) {
            log.info("payteller webhook: event='{}' already processed — ignored", eventId);
            return;
        }

        Map<String, Object> data = PayTellerClient.data(event);
        String reference = firstNonBlank(str(data.get("reference")),
                str(data.get("merchant_reference")));
        String providerPaymentId = str(data.get("id"));

        PayTellerDeposit deposit = null;
        if (reference != null) deposit = deposits.findById(reference).orElse(null);
        if (deposit == null && providerPaymentId != null) {
            deposit = deposits.findByProviderPaymentId(providerPaymentId).orElse(null);
        }
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so the provider
            // stops retrying an event we can never settle.
            log.warn("payteller webhook: unknown reference='{}' paymentId='{}' — ignored",
                    reference, providerPaymentId);
            recordEvent(eventId, type, reference);
            return;
        }
        if (deposit.isCredited()) {
            log.info("payteller webhook: ref='{}' already credited — ignored",
                    deposit.getReference());
            recordEvent(eventId, type, deposit.getReference());
            return;
        }

        log.info("payteller webhook: ref='{}' type='{}'", deposit.getReference(), type);
        if ("payment.successful".equals(type)) {
            // Re-verify before crediting: the webhook is the signal,
            // the authenticated GET by reference is the lock.
            verifyByReferenceAndCredit(deposit);
        } else if ("payment.failed".equals(type)) {
            if (!deposit.isCredited() && "pending".equals(deposit.getStatus())) {
                markFailed(deposit, "payment_failed",
                        "The payment failed. Please try again.");
            }
        }
        recordEvent(eventId, type, deposit.getReference());
    }

    private void recordEvent(String eventId, String type, String reference) {
        if (eventId == null) return;
        try {
            PayTellerWebhookEvent row = new PayTellerWebhookEvent();
            row.setEventId(eventId);
            row.setEventType(type);
            row.setReference(reference);
            row.setReceivedAt(Instant.now());
            webhookEvents.save(row);
        } catch (Exception e) {
            // Racing duplicate delivery: the other copy recorded it.
            log.warn("payteller webhook: event='{}' record failed: {}", eventId, e.getMessage());
        }
    }

    /**
     * Webhook settlement: GET /payments/{reference} and credit only
     * on a verified successful exact match. Throws when the read
     * could not be completed or does not (yet) confirm success, so
     * the provider retries the delivery.
     */
    private void verifyByReferenceAndCredit(PayTellerDeposit deposit) {
        PayTellerSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) {
            throw new IllegalStateException(
                    "PayTeller settings unreadable — webhook cannot be verified.");
        }
        PayTellerClient.Response resp;
        try {
            resp = client.getPaymentByReference(
                    cfg.baseUrl(), cfg.credentials(), deposit.getReference());
        } catch (PayTellerClient.TimeoutException e) {
            throw new ApiException("Deposit check timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "PAYTELLER_UNAVAILABLE");
        }
        if (resp.status() < 200 || resp.status() >= 300 || PayTellerClient.failed(resp.body())) {
            log.warn("payteller webhook verify: ref='{}' provider status={} code='{}'",
                    deposit.getReference(), resp.status(),
                    PayTellerClient.errorCode(resp.body()));
            throw mapProviderError(resp.status() >= 400 ? resp.status() : 502,
                    PayTellerClient.errorMessage(resp.body()));
        }
        Map<String, Object> data = PayTellerClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus != null) deposit.setProviderStatus(providerStatus);
        if (!PayTellerSupport.isSuccessfulStatus(providerStatus)) {
            // Webhook said successful, the lock does not (yet):
            // retry the delivery rather than credit or drop it.
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            throw new IllegalStateException(
                    "PayTeller re-verify not successful yet for " + deposit.getReference());
        }
        if (!creditIfMatches(deposit, data)) {
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            throw new IllegalStateException(
                    "PayTeller verification mismatch for " + deposit.getReference());
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    // ─── Verify / credit ──────────────────────────────────────────────────

    /**
     * Poll settlement: direct status for the SMS-code flag (when a
     * prompt is out), then the authenticated verify endpoint as the
     * credit authority — never credit on the direct status alone.
     * Throws ApiException only when the verify read could not be
     * completed (timeout/unreachable/5xx/auth) so callers can choose
     * retry vs local state; a definitive provider answer never throws.
     */
    private void verifyAndReconcile(PayTellerDeposit deposit) {
        PayTellerSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) return;

        String state = deposit.getState();
        if ("submitting".equals(state) || "submitted".equals(state)
                || "code_required".equals(state)) {
            refreshCodeFlag(deposit);
        }

        PayTellerClient.Response resp;
        try {
            resp = deposit.getProviderPaymentId() != null
                    ? client.verifyPayment(cfg.baseUrl(), cfg.credentials(),
                            deposit.getProviderPaymentId())
                    : client.getPaymentByReference(cfg.baseUrl(), cfg.credentials(),
                            deposit.getReference());
        } catch (PayTellerClient.TimeoutException e) {
            throw new ApiException("Deposit check timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "PAYTELLER_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            log.warn("payteller verify: ref='{}' not found provider-side — keeping local status='{}'",
                    deposit.getReference(), deposit.getStatus());
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            return;
        }
        if (resp.status() < 200 || resp.status() >= 300 || PayTellerClient.failed(resp.body())) {
            log.warn("payteller verify: ref='{}' provider status={} code='{}'",
                    deposit.getReference(), resp.status(),
                    PayTellerClient.errorCode(resp.body()));
            if (resp.status() >= 500 || resp.status() == 401 || resp.status() == 403) {
                throw mapProviderError(resp.status(),
                        PayTellerClient.errorMessage(resp.body()));
            }
            return;
        }

        Map<String, Object> data = PayTellerClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus == null) {
            log.warn("payteller verify: ref='{}' response has no status — keeping local state",
                    deposit.getReference());
            return;
        }
        String previousStatus = deposit.getStatus();
        deposit.setProviderStatus(providerStatus);
        String mapped = PayTellerSupport.mapStatus(providerStatus);
        if (!mapped.equals(previousStatus)) {
            log.info("payteller verify: ref='{}' status {} -> {} (provider='{}')",
                    deposit.getReference(), previousStatus, mapped, providerStatus);
        }

        switch (mapped) {
            case "success" -> creditIfMatches(deposit, data);
            case "failed" -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("failed");
                    deposit.setState("failed");
                    clearUrls(deposit);
                    deposit.setFailureCode("payment_failed");
                    deposit.setFailureMessage(firstNonBlank(
                            PayTellerSupport.scrubMessage(
                                    PayTellerClient.errorMessage(data)),
                            PayTellerSupport.scrubMessage(
                                    PayTellerClient.errorMessage(resp.body())),
                            "The payment failed. Please try again."));
                }
            }
            default -> {
                // Pending/processing: never failed, never re-charged.
                // An explicitly refused/cancelled row stays failed —
                // no prompt is out for it to complete.
                if (!deposit.isCredited()
                        && !"failed".equals(deposit.getState())
                        && !"cancelled".equals(deposit.getState())) {
                    deposit.setStatus("pending");
                    deposit.setFailureCode(null);
                    deposit.setFailureMessage(null);
                }
            }
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Direct-status poll for the moolre_code_required flag. Best-effort. */
    private void refreshCodeFlag(PayTellerDeposit deposit) {
        String statusUrl = decryptUrl(
                deposit.getDirectStatusUrlEncrypted(), deposit.getReference());
        if (statusUrl == null) return;
        try {
            PayTellerClient.Response resp = client.getDirectStatus(statusUrl);
            if (resp.status() < 200 || resp.status() >= 300
                    || PayTellerClient.failed(resp.body())) {
                log.warn("payteller status: ref='{}' direct status poll status={}",
                        deposit.getReference(), resp.status());
                return;
            }
            PayTellerSupport.Quote parsed = PayTellerSupport.parseQuote(resp.body());
            if (!deposit.isCredited() && "pending".equals(deposit.getStatus())) {
                deposit.setState(parsed.codeRequired() ? "code_required" : "submitted");
            }
        } catch (Exception e) {
            // The verify endpoint below is the authority.
            log.warn("payteller status: ref='{}' direct status poll failed: {}",
                    deposit.getReference(), e.getMessage());
        }
    }

    /**
     * Credit the FULL requested amount exactly once, after checking
     * the verified payment against the record: status successful
     * ("success" normalised), amount exactly the requested GHS,
     * currency GHS, reference ours. A mismatch never credits and
     * flags the row for manual review. Works from any prior state
     * (incl. failed — late confirmation). Returns true when the row
     * is credited (including already-credited replays).
     */
    private boolean creditIfMatches(PayTellerDeposit deposit, Map<String, Object> data) {
        if (deposit.isCredited()) {
            deposit.setStatus("success");
            deposit.setState("completed");
            clearUrls(deposit);
            return true;
        }
        String providerStatus = str(data.get("status"));
        String currency = str(data.get("currency"));
        String reference = firstNonBlank(str(data.get("reference")),
                str(data.get("merchant_reference")));
        boolean matches = PayTellerSupport.isSuccessfulStatus(providerStatus)
                && PayTellerSupport.amountMatches(data.get("amount"), deposit.getAmountGhs())
                && "GHS".equalsIgnoreCase(currency == null ? "" : currency)
                && deposit.getReference().equals(reference);
        if (!matches) {
            log.error("payteller credit refused: ref='{}' providerStatus='{}' "
                            + "amount='{}' currency='{}' reference='{}' recordedGhs={}",
                    deposit.getReference(), providerStatus, data.get("amount"),
                    currency, reference, deposit.getAmountGhs());
            deposit.setStatus("failed");
            deposit.setState("failed");
            clearUrls(deposit);
            deposit.setFailureCode("verification_mismatch");
            deposit.setFailureMessage(
                    "Payment verification did not match the deposit — manual review required.");
            return false;
        }

        String providerPaymentId = firstNonBlank(str(data.get("id")),
                str(data.get("transaction_id")));
        if (providerPaymentId != null) deposit.setProviderPaymentId(providerPaymentId);

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "payteller");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", "GHS");
        metadata.put("phone", deposit.getPhone() == null ? "" : deposit.getPhone());
        metadata.put("network", deposit.getNetwork() == null ? "" : deposit.getNetwork());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("payteller credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("payteller credit: ref='{}' already processed — skipping",
                    deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("success");
        deposit.setState("completed");
        deposit.setProviderStatus(providerStatus);
        clearUrls(deposit);
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);

        // Referral commission, same as the other Ghana MoMo deposit
        // paths: idempotent per reference, failures never roll back
        // the credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), deposit.getAmountGhs(), deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("payteller credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
        return true;
    }

    // ─── Error mapping ────────────────────────────────────────────────────

    /**
     * Provider HTTP status + message -> our API error. Merchant-
     * account-limit refusals (423 / receiving-limit / face-
     * verification wording) and credential/reachability failures
     * become the clean 503 temporary-unavailable message — the
     * provider wording is logged server-side only. Every other
     * provider message keeps its meaning with the provider name
     * scrubbed to "Mobile money". 401/403 mean our credential config
     * is wrong — a server-side 502, not the customer's fault.
     */
    static ApiException mapProviderError(int status, String providerMessage) {
        if (PayTellerSupport.isMerchantLimit(status, providerMessage)
                || PayTellerSupport.isUnavailableMessage(providerMessage)) {
            log.error("payteller merchant limit / unavailable — deposits unavailable: status={} message='{}'",
                    status, providerMessage);
            return new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.SERVICE_UNAVAILABLE, "DEPOSITS_UNAVAILABLE");
        }
        String scrubbed = PayTellerSupport.scrubMessage(providerMessage);
        String message = scrubbed != null ? scrubbed
                : "The deposit was rejected (HTTP " + status + ").";
        return switch (status) {
            case 400, 402, 410, 422 -> ApiException.badRequest("PAYTELLER_REJECTED", message);
            case 409 -> new ApiException(message, HttpStatus.CONFLICT, "PAYTELLER_CONFLICT");
            case 429 -> new ApiException(message, HttpStatus.TOO_MANY_REQUESTS,
                    "PAYTELLER_RATE_LIMITED");
            case 401, 403 -> new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.BAD_GATEWAY, "PAYTELLER_NOT_CONFIGURED");
            default -> new ApiException(
                    scrubbed != null ? scrubbed : PayTellerSupport.UNAVAILABLE_MESSAGE,
                    HttpStatus.BAD_GATEWAY, "PAYTELLER_UNAVAILABLE");
        };
    }

    /** Stored failure code: provider code when sent, else provider_error_{status}. */
    private static String failureCode(PayTellerClient.Response resp) {
        String code = PayTellerClient.errorCode(resp.body());
        return code != null ? code : "provider_error_" + resp.status();
    }

    /** User-safe stored failure wording for a provider refusal. */
    private static String scrubbedOrGeneric(PayTellerClient.Response resp, String message) {
        if (PayTellerSupport.isMerchantLimit(resp.status(), message)
                || PayTellerSupport.isUnavailableMessage(message)) {
            return PayTellerSupport.UNAVAILABLE_MESSAGE;
        }
        String scrubbed = PayTellerSupport.scrubMessage(message);
        return scrubbed != null ? scrubbed : "The payment failed. Please try again.";
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static Map<String, Object> directUrls(Map<String, Object> data) {
        Object direct = data.get("direct");
        if (direct instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return Map.of();
    }

    /** Quote policy -> JSON text for storage (exact type preserved on decode). */
    private String encodePolicy(Object policy) {
        if (policy == null) return null;
        try {
            return objectMapper.writeValueAsString(policy);
        } catch (Exception e) {
            return policy.toString();
        }
    }

    /** Stored quote policy JSON -> the raw provider value for fee_authorization. */
    private Object decodePolicy(String stored) {
        if (stored == null || stored.isBlank()) return null;
        try {
            return objectMapper.readValue(stored, Object.class);
        } catch (Exception e) {
            return stored;
        }
    }

    private String decryptUrl(String storedEncrypted, String reference) {
        if (storedEncrypted == null || storedEncrypted.isBlank()) return null;
        try {
            String url = PayTellerSettingsCrypto.decrypt(jwtSecret, storedEncrypted);
            return PayTellerSupport.assertDirectUrl(url);
        } catch (Exception e) {
            log.warn("payteller: direct url undecryptable/invalid ref='{}'", reference);
            return null;
        }
    }

    private static void clearUrls(PayTellerDeposit deposit) {
        deposit.setDirectStatusUrlEncrypted(null);
        deposit.setDirectPayUrlEncrypted(null);
        deposit.setDirectSmsUrlEncrypted(null);
    }

    private PayTellerDeposit ownedDeposit(User user, String reference) {
        PayTellerDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(PayTellerDeposit deposit, String code, String message) {
        if (deposit.isCredited()) return;
        deposit.setStatus("failed");
        deposit.setState("failed");
        clearUrls(deposit);
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Quote view: {principal, providerFee, total, currency:"GHS", networks?}. */
    private Map<String, Object> quoteView(PayTellerDeposit deposit, List<String> networks) {
        Map<String, Object> quote = new LinkedHashMap<>();
        quote.put("principal", deposit.getQuotePrincipal());
        quote.put("providerFee", deposit.getQuoteFee());
        quote.put("total", deposit.getQuoteTotal());
        quote.put("currency", "GHS");
        if (networks != null) quote.put("networks", networks);
        return quote;
    }

    /**
     * Contract view for confirm/code/cancel/status:
     * {reference, status, state, credited, amount, quote?,
     * nextAction, codeRequired, failureMessage}. nextAction is
     * confirm_direct while quoted, submit_code while code_required,
     * approve_prompt while a prompt is out, else null. A cancelled
     * row reads status "cancelled" (stored status stays failed).
     */
    private Map<String, Object> statusView(PayTellerDeposit deposit) {
        String state = deposit.getState();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", "cancelled".equals(state) ? "cancelled" : deposit.getStatus());
        view.put("state", state);
        view.put("credited", deposit.isCredited());
        view.put("amount", deposit.getAmountGhs());
        view.put("network", deposit.getNetwork());
        if (deposit.getQuoteTotal() != null) {
            view.put("quote", quoteView(deposit, null));
        }
        String nextAction = null;
        if ("pending".equals(deposit.getStatus())) {
            nextAction = switch (state == null ? "" : state) {
                case "quoted" -> "confirm_direct";
                case "code_required" -> "submit_code";
                case "submitting", "submitted" -> "approve_prompt";
                default -> "approve_prompt";
            };
        }
        view.put("nextAction", nextAction);
        view.put("codeRequired", "code_required".equals(state));
        view.put("failureMessage", deposit.getFailureMessage());
        view.put("message", deposit.getFailureMessage());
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
