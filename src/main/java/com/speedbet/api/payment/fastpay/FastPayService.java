package com.speedbet.api.payment.fastpay;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.FastPaySettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.user.User;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * FastPay direct MoMo push deposits for CrownBet (Ghana GHS only).
 *
 * Flow: POST /v1/charges/charge (amount decimal GHS, Idempotency-Key
 * = our cbfp- reference) sends the MoMo approval prompt straight to
 * the customer's phone — no hosted page, no redirect, no OTP step.
 * FastPay POSTs a signed webhook (x-fastpay-signature, HMAC-SHA256
 * hex over the raw body, keyed with the webhook signing secret) and
 * the status endpoint polls; money only ever moves after an API
 * verify (GET /v1/charges/verify/:reference) confirms SUCCESS with
 * the exact GHS amount — the webhook body alone never credits.
 *
 * Money rules:
 *  - the customer is credited the FULL GHS amount, no fee on top
 *    (provider fee/net_amount on verify are audit only);
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata currency=GHS) — the central hook, so the
 *    CrownBet 50% first-deposit bonus and the withdrawal-gate deposit
 *    counting fire exactly as on every other rail, and replays 409
 *    instead of double-crediting;
 *  - a FAILED verify is NOT terminal: a late verified SUCCESS still
 *    credits;
 *  - on a charge timeout the outcome is unknown — the pending row is
 *    kept and the original reference is verified, never re-charged
 *    (a second charge could double-charge the customer);
 *  - starting a deposit requires FastPay to be the single active
 *    Ghana gateway (409 GATEWAY_INACTIVE otherwise) and the rail
 *    enabled with both secrets saved; status, webhook and reconcile
 *    completion are never blocked by a gateway switch or the enabled
 *    flag, so in-flight money always credits.
 *
 * Provider errors {status:false, message} surface the message
 * verbatim. The secrets are never logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FastPayService {

    private static final String REF_PREFIX = "cbfp-";

    private final FastPaySettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final FastPayDepositRepository deposits;
    private final FastPayClient client;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;

    // ─── Deposit initiation ───────────────────────────────────────────────

    public Map<String, Object> initiateDeposit(User user, HttpServletRequest request,
                                               Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter an amount and phone number.");
        // CrownBet scope: stamped crown_bet account, phone-only account
        // (CrownBet by construction — same test as the first-deposit
        // bonus), or a request from the CrownBet origin.
        boolean crownBet = user.isCrownBet() || user.getEmail() == null
                || MsportOrigin.isCrownBet(request);
        if (!crownBet) {
            throw ApiException.forbidden("FASTPAY_CROWNBET_ONLY",
                    "FastPay deposits are only available on CrownBet.");
        }
        // Single-active Ghana gateway: new FastPay deposits are
        // refused (409 GATEWAY_INACTIVE) while another rail is active.
        // OTP/status/webhook completion are never blocked, so in-flight
        // payments still credit after a switch.
        ghanaGateway.requireFastPayActive();

        FastPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()
                || cfg.webhookSecret() == null || cfg.webhookSecret().isBlank()) {
            throw new ApiException("FastPay is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "FASTPAY_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException("FastPay deposits are currently unavailable — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "FASTPAY_DISABLED");
        }

        BigDecimal amount;
        try {
            amount = FastPaySupport.exactAmount(parseAmount(req.get("amount")));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (amount.compareTo(FastPaySupport.MIN_AMOUNT_GHS) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS 1.00");
        }
        if (amount.compareTo(FastPaySupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS " + FastPaySupport.MAX_AMOUNT_GHS.toPlainString());
        }

        String phoneRaw = firstNonBlank(str(req.get("phone")), str(req.get("phone_number")),
                user.getPhone());
        String phone = FastPaySupport.normaliseGhanaPhone(phoneRaw);
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }
        String networkRaw = firstNonBlank(str(req.get("network")), str(req.get("provider")));
        if (FastPaySupport.networkInvalid(networkRaw)) {
            throw ApiException.badRequest("Choose a valid network: MTN, Telecel or AT.");
        }
        String network = FastPaySupport.normaliseNetwork(networkRaw);
        if (network == null) network = FastPaySupport.networkForPhone(phone);
        if (network == null) {
            throw ApiException.badRequest("Choose your mobile network: MTN, Telecel or AT.");
        }
        String email = FastPaySupport.chargeEmail(user.getEmail(), phone);

        String reference = REF_PREFIX + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        FastPayDeposit deposit = new FastPayDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(amount);
        deposit.setPhone(phone);
        deposit.setNetwork(network);
        deposit.setEmail(email);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if the response is lost, the
        // webhook/poll still settles against this row.
        deposits.save(deposit);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amount);
        body.put("email", email);
        body.put("phone", phone);
        body.put("network", network);
        body.put("reference", reference);

        FastPayClient.Response resp;
        try {
            resp = client.charge(cfg.baseUrl(), cfg.secretKey(), body);
        } catch (FastPayClient.TimeoutException e) {
            // Unknown outcome: the prompt may already be on the
            // customer's phone. Keep the pending row and hand back the
            // reference — the frontend polls the status endpoint, which
            // verifies this same reference. NEVER re-charge it.
            log.warn("fastpay initiate: ref='{}' timed out — outcome unknown, verify will settle it",
                    reference);
            return chargeView(deposit, "approve_prompt", true);
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300 || FastPayClient.failed(resp.body())) {
            String message = FastPayClient.errorMessage(resp.body());
            markFailed(deposit, "provider_error_" + resp.status(),
                    message != null ? message
                            : "FastPay rejected the deposit (HTTP " + resp.status() + ").");
            log.warn("fastpay initiate: ref='{}' provider status={}", reference, resp.status());
            throw FastPayClient.providerApiException(
                    resp.status() >= 400 ? resp.status() : 400, message);
        }

        Map<String, Object> data = FastPayClient.data(resp.body());
        String providerRef = str(data.get("reference"));
        if (providerRef != null && !providerRef.equals(reference)) {
            log.warn("fastpay initiate: ref='{}' provider echoed different reference='{}' — keeping ours",
                    reference, providerRef);
        }
        String providerStatus = str(data.get("status"));
        String nextAction = "approve_prompt";
        deposit.setProviderStatus(providerStatus);
        deposit.setNextAction(nextAction);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        log.info("fastpay initiate: ref='{}' status='{}' nextAction='{}' amountGhs={} network={}",
                reference, providerStatus, nextAction, amount, network);

        if ("success".equals(FastPaySupport.mapStatus(providerStatus))) {
            // Already settled provider-side: verify + credit now so the
            // customer is not left polling a finished payment.
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("fastpay initiate: ref='{}' immediate verify failed: {}",
                        reference, e.getMessage());
            }
            return chargeView(deposit, null, false);
        }
        if ("failed".equals(FastPaySupport.mapStatus(providerStatus))) {
            String message = FastPayClient.errorMessage(resp.body());
            markFailed(deposit, "payment_failed",
                    message != null ? message : "The payment failed. Please try again.");
            return chargeView(deposit, null, false);
        }
        return chargeView(deposit, nextAction != null ? nextAction : "approve_prompt", false);
    }

    // ─── Status poll (verifies with the provider) ─────────────────────────

    public Map<String, Object> status(User user, String reference) {
        FastPayDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()) {
            FastPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && cfg.secretKey() != null && !cfg.secretKey().isBlank()) {
                try {
                    verifyAndReconcile(cfg, deposit);
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("fastpay status: ref='{}' verify failed: {}",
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
     * pending, so the server keeps verifying recent uncredited rows on
     * its own — provider success credits exactly once (WalletService
     * dedupe), terminal failure is recorded, and rows older than 24h
     * stop being polled. Bounded per run. Runs regardless of the
     * active gateway / enabled flag: in-flight money always credits.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void reconcilePendingDeposits() {
        FastPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) return;
        List<FastPayDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "failed"),
                    Instant.now().minus(Duration.ofHours(24)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("fastpay reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        for (FastPayDeposit deposit : rows) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("fastpay reconcile: ref='{}' verify failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (!rows.isEmpty()) {
            log.info("fastpay reconcile: checked {} uncredited deposit(s)", rows.size());
        }
    }

    // ─── Webhook (signature already verified by the controller) ───────────

    /**
     * Handle a signature-verified webhook event.
     * The body only identifies the reference — credit requires an API
     * verify confirming success with exact amount/currency. Returns
     * normally for every handled/ignored outcome (the controller
     * answers 200); throws only when verify itself could not be
     * completed, so FastPay retries.
     */
    public void handleWebhook(Map<String, Object> event) {
        String type = firstNonBlank(str(event.get("event")), str(event.get("type")));
        if ("test.ping".equals(type)) {
            log.info("fastpay webhook: test.ping received");
            return;
        }
        String reference = webhookReference(event);
        if (reference == null) {
            log.warn("fastpay webhook: no reference in body event='{}' — ignored", type);
            return;
        }
        FastPayDeposit deposit = deposits.findById(reference).orElse(null);
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so FastPay stops
            // retrying an event we can never settle.
            log.warn("fastpay webhook: unknown reference='{}' — ignored", reference);
            return;
        }
        if (deposit.isCredited()) {
            log.info("fastpay webhook: ref='{}' already credited — ignored", reference);
            return;
        }
        FastPaySettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new IllegalStateException("FastPay secret not configured — webhook cannot be verified.");
        }
        log.info("fastpay webhook: ref='{}' event='{}' — verifying with provider",
                reference, type);
        verifyAndReconcile(cfg, deposit);
    }

    // ─── Verify / credit ──────────────────────────────────────────────────

    /**
     * GET /v1/charges/verify/:reference and apply the result.
     * Throws ApiException only when verify could not be completed
     * (timeout/unreachable/5xx) so callers can choose retry vs local
     * state; a definitive provider answer never throws.
     */
    private void verifyAndReconcile(FastPaySettingsService.Resolved cfg, FastPayDeposit deposit) {
        FastPayClient.Response resp;
        try {
            resp = client.verify(cfg.baseUrl(), cfg.secretKey(), deposit.getReference());
        } catch (FastPayClient.TimeoutException e) {
            throw new ApiException("FastPay verify timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "FASTPAY_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            // Provider has no record (yet) — e.g. a charge that never
            // landed. Keep the local state; never credit.
            log.warn("fastpay verify: ref='{}' not found provider-side — keeping local status='{}'",
                    deposit.getReference(), deposit.getStatus());
            return;
        }
        if (FastPayClient.failed(resp.body())) {
            // {status:false, message} — e.g. reference not found yet.
            // Keep the local state; never credit from an error body.
            log.warn("fastpay verify: ref='{}' provider error status={} message='{}'",
                    deposit.getReference(), resp.status(),
                    FastPayClient.errorMessage(resp.body()));
            return;
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            log.warn("fastpay verify: ref='{}' provider status={}",
                    deposit.getReference(), resp.status());
            throw FastPayClient.providerApiException(resp.status(),
                    FastPayClient.errorMessage(resp.body()));
        }

        Map<String, Object> data = FastPayClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus == null) {
            log.warn("fastpay verify: ref='{}' response has no status — keeping local state",
                    deposit.getReference());
            return;
        }
        String previousStatus = deposit.getStatus();
        deposit.setProviderStatus(providerStatus);
        String mapped = FastPaySupport.mapStatus(providerStatus);
        if (!mapped.equals(previousStatus)) {
            log.info("fastpay verify: ref='{}' status {} -> {} (provider='{}')",
                    deposit.getReference(), previousStatus, mapped, providerStatus);
        }

        switch (mapped) {
            case "success" -> creditIfMatches(deposit, data);
            case "failed" -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("failed");
                    deposit.setFailureCode("payment_failed");
                    deposit.setFailureMessage(firstNonBlank(
                            FastPayClient.errorMessage(data),
                            FastPayClient.errorMessage(resp.body()),
                            "The payment failed. Please try again."));
                }
            }
            default -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("pending");
                    deposit.setFailureCode(null);
                    deposit.setFailureMessage(null);
                }
            }
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /**
     * Credit the FULL recorded amount exactly once, after checking the
     * verified reference and exact decimal GHS amount against the
     * record (currency, when the provider sends one, must be GHS).
     * A mismatch never credits. Works from any prior state (incl.
     * failed — late confirmation). Provider fee/net_amount are audit
     * only; the customer always gets the full gross.
     */
    private void creditIfMatches(FastPayDeposit deposit, Map<String, Object> data) {
        if (deposit.isCredited()) {
            deposit.setStatus("success");
            return;
        }
        String ref = str(data.get("reference"));
        if (ref != null && !ref.equals(deposit.getReference())) {
            log.error("fastpay credit refused: reference mismatch deposit='{}' provider='{}'",
                    deposit.getReference(), ref);
            return;
        }
        String currency = str(data.get("currency"));
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) {
            log.error("fastpay credit refused: currency='{}' ref='{}'",
                    currency, deposit.getReference());
            deposit.setStatus("failed");
            deposit.setFailureCode("currency_mismatch");
            deposit.setFailureMessage("Provider currency did not match the deposit — manual review required.");
            return;
        }
        if (!FastPaySupport.amountMatches(data.get("amount"), deposit.getAmountGhs())) {
            log.error("fastpay credit refused: amount mismatch ref='{}' recordedGhs={} provider='{}'",
                    deposit.getReference(), deposit.getAmountGhs(), data.get("amount"));
            deposit.setStatus("failed");
            deposit.setFailureCode("amount_mismatch");
            deposit.setFailureMessage("Provider amount did not match the deposit — manual review required.");
            return;
        }

        deposit.setFeeGhs(FastPaySupport.parseProviderAmount(data.get("fee")));
        deposit.setNetAmountGhs(FastPaySupport.parseProviderAmount(data.get("net_amount")));

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "fastpay");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", "GHS");
        metadata.put("phone", deposit.getPhone() == null ? "" : deposit.getPhone());
        metadata.put("network", deposit.getNetwork() == null ? "" : deposit.getNetwork());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("fastpay credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("fastpay credit: ref='{}' already processed — skipping", deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("success");
        deposit.setProviderStatus("SUCCESS");
        deposit.setNextAction(null);
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);

        // Referral commission, same as the other Ghana MoMo deposit
        // paths: idempotent per reference, failures never roll back the
        // credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), deposit.getAmountGhs(), deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("fastpay credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private FastPayDeposit ownedDeposit(User user, String reference) {
        FastPayDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(FastPayDeposit deposit, String code, String message) {
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Contract view for initiate: {reference, status, nextAction}. */
    private Map<String, Object> chargeView(FastPayDeposit deposit, String nextAction,
                                           boolean unknownOutcome) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("nextAction", nextAction);
        if (unknownOutcome) view.put("unknownOutcome", true);
        if (deposit.getFailureMessage() != null) {
            view.put("failureMessage", deposit.getFailureMessage());
        view.put("message", deposit.getFailureMessage());
            view.put("message", deposit.getFailureMessage());
        }
        return view;
    }

    /** Contract view for status: {reference, status, credited, amount, failureMessage}. */
    private Map<String, Object> statusView(FastPayDeposit deposit) {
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

    /** Reference from a webhook body: reference | data.reference | data.transaction.reference. */
    @SuppressWarnings("unchecked")
    private static String webhookReference(Map<String, Object> event) {
        if (event == null) return null;
        String ref = str(event.get("reference"));
        if (ref != null) return ref;
        Object nested = event.get("data");
        if (nested instanceof Map<?, ?> m) {
            ref = str(((Map<String, Object>) m).get("reference"));
            if (ref != null) return ref;
            Object transaction = ((Map<String, Object>) m).get("transaction");
            if (transaction instanceof Map<?, ?> tm) {
                return str(((Map<String, Object>) tm).get("reference"));
            }
        }
        return null;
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

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }
}
