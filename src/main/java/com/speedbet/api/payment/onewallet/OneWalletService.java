package com.speedbet.api.payment.onewallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.DepositPauseService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.OneWalletSettingsService;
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
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * One Wallet deposits for MSport (Ghana MoMo direct prompt, Nigeria
 * bank transfer / card on the One Wallet checkout page), plus the
 * super-admin passthroughs (test, webhook registration, fees, payout
 * to the saved account / Nigeria bank, refunds).
 *
 * Scope: this backend is shared with other skins, so One Wallet
 * deposits are MSport-client only (X-Client: msport or the MSport
 * origin — CrownBet sends the same X-Client header and is the skin
 * the single-active Ghana gateway selection belongs to). Every other
 * skin is refused plainly and keeps its existing rails untouched.
 *
 * Money rules:
 *  - amounts are integer minor units; the customer fee is charged ON
 *    TOP of the requested amount and the wallet is credited the
 *    confirmed merchant_amount exactly once;
 *  - credit only on a re-queried {@code succeeded} intent (webhook is
 *    the doorbell, re-query is the proof — never the redirect, never
 *    the webhook body alone), through WalletService.credit with
 *    providerRef = reference so replays 409 instead of double-crediting
 *    and the central deposit hooks (first-deposit bonus, withdrawal
 *    gate counting, referral commission) fire as on every other rail;
 *  - unknown / manual_review never credits and never re-charges;
 *  - a lost create response is recovered by replaying the SAME
 *    Idempotency-Key with the SAME body, never by creating a second
 *    intent for the same deposit;
 *  - starting a deposit requires One Wallet to be the selected active
 *    gateway for the country, the key configured, the rail enabled
 *    and deposits not paused — another gateway is never silently
 *    substituted. Completion (status, OTP, webhook) is never blocked
 *    by a later switch or pause, so money in flight always credits.
 *
 * Payout limitation (guide §13): a Ghana payout names NO destination
 * and can only land in the merchant's saved MoMo payout account — it
 * cannot pay bettors. Nigeria payouts go to a resolved, name-confirmed
 * bank account. Both are super-admin only here.
 *
 * The secret key, client secrets and OTPs are never logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OneWalletService {

    private static final String REF_PREFIX = "msow-";

    private final OneWalletSettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final DepositPauseService depositPause;
    private final OneWalletClient client;
    private final OneWalletDepositRepository deposits;
    private final OneWalletWebhookEventRepository webhookEvents;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;
    private final ObjectMapper objectMapper;

    /** Env default for the NGN min deposit, same pattern as the Flutterwave NG rail. */
    @Value("${app.platform.min-deposit-amount-ngn:2000}")
    private BigDecimal minDepositNgnDefault;

    // ─── Deposit initiation ───────────────────────────────────────────────

    public Map<String, Object> initiateDeposit(User user, HttpServletRequest request,
                                               Map<String, Object> req) {
        if (user == null) throw ApiException.unauthorized("UNAUTHORIZED", "Please log in first.");
        if (req == null) throw ApiException.badRequest("Enter an amount.");
        requireMsportClient(request);
        depositPause.requireDepositsOpen();

        String currency = normaliseCurrency(str(req.get("currency")));
        String method = normaliseMethod(str(req.get("method")), currency);
        requireSelectedForCountry(currency);
        OneWalletSettingsService.Resolved cfg = requireConfigured();

        BigDecimal amount = parseAmount(req.get("amount"));
        long requestedMinor;
        try {
            requestedMinor = OneWalletSupport.toMinor(amount);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        checkAmountLimits(currency, amount);

        String phone = null;
        String network = null;
        if ("GHS".equals(currency) && "mobile_money".equals(method)) {
            phone = OneWalletSupport.normaliseGhanaPhone(
                    firstNonBlank(str(req.get("phone")), user.getPhone()));
            if (phone == null) {
                throw ApiException.badRequest("invalid_number",
                        "Enter a valid Ghana mobile number.");
            }
            network = OneWalletSupport.normaliseNetwork(str(req.get("network")));
            if (network == null) {
                throw ApiException.badRequest("invalid_network",
                        "Choose the network this number belongs to: MTN, Telecel or AirtelTigo.");
            }
        } else if (str(req.get("phone")) != null) {
            phone = str(req.get("phone"));
        }

        String reference = REF_PREFIX + UUID.randomUUID().toString().replace("-", "");
        String idempotencyKey = UUID.randomUUID().toString();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", requestedMinor);
        body.put("currency", currency);
        body.put("method", method);
        if (network != null) body.put("network", network);
        Map<String, Object> customer = new LinkedHashMap<>();
        if (phone != null) customer.put("phone", phone);
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            customer.put("email", user.getEmail());
        }
        String name = accountName(user);
        if (name != null) customer.put("name", name);
        if (!customer.isEmpty()) body.put("customer", customer);
        body.put("reference", reference);
        String returnUrl = firstNonBlank(str(req.get("returnUrl")), str(req.get("return_url")));
        if (returnUrl != null) body.put("return_url", returnUrl);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("user_id", user.getId().toString());
        metadata.put("client", "msport");
        metadata.put("currency", currency);
        body.put("metadata", metadata);

        String createBody;
        try {
            createBody = objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw ApiException.internal("Could not build the deposit request.");
        }

        Instant now = Instant.now();
        OneWalletDeposit deposit = new OneWalletDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setIdempotencyKey(idempotencyKey);
        deposit.setCreateBody(createBody);
        deposit.setCurrency(currency);
        deposit.setMethod(method);
        deposit.setNetwork(network);
        deposit.setPhone(phone);
        deposit.setRequestedMinor(requestedMinor);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if the response is lost, the
        // webhook/poll/replay still settles against this row.
        deposits.save(deposit);

        OneWalletClient.ProviderResponse resp;
        try {
            resp = client.createIntent(cfg, body, idempotencyKey);
        } catch (OneWalletClient.ProviderTimeoutException e) {
            // Unknown outcome: the intent may exist provider-side. Keep
            // the pending row; status/reconcile replays the same
            // Idempotency-Key to recover it. NEVER create a second one.
            log.warn("onewallet initiate: ref='{}' timed out — outcome unknown, replay will settle it",
                    reference);
            Map<String, Object> view = initView(deposit, null, null);
            view.put("unknownOutcome", true);
            return view;
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (!resp.ok()) {
            ApiException error = OneWalletClient.providerException(resp);
            markFailed(deposit, error.getCode(), error.getMessage());
            log.warn("onewallet initiate: ref='{}' provider status={} code='{}'",
                    reference, resp.status(), error.getCode());
            throw error;
        }

        applyIntentFields(deposit, resp.body());
        deposits.save(deposit);
        log.info("onewallet initiate: ref='{}' intent='{}' status='{}' nextAction='{}' {} {}",
                reference, deposit.getIntentId(), deposit.getProviderStatus(),
                deposit.getNextActionType(), currency, requestedMinor);
        return initView(deposit, resp.body(), OneWalletSupport.readNextAction(resp.body()));
    }

    // ─── Status poll (re-queries and credits once) ────────────────────────

    public Map<String, Object> status(User user, String reference) {
        OneWalletDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited() && !"failed".equals(deposit.getStatus())) {
            OneWalletSettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && cfg.configured()) {
                try {
                    requeryAndApply(cfg, deposit);
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("onewallet status: ref='{}' re-query failed: {}",
                            reference, e.getMessage());
                }
            }
        }
        return statusView(deposit);
    }

    // ─── OTP submit ───────────────────────────────────────────────────────

    public Map<String, Object> submitOtp(User user, Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter the code sent to your phone.");
        String reference = str(req.get("reference"));
        String otp = str(req.get("otp"));
        if (otp == null) {
            throw ApiException.badRequest("otp_required", "Enter the code sent to your phone.");
        }
        OneWalletDeposit deposit = ownedDeposit(user, reference);
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        ensureIntentId(cfg, deposit);
        if (deposit.getIntentId() == null) {
            throw new ApiException(
                    "This deposit is still being confirmed — please wait a moment and try again.",
                    HttpStatus.CONFLICT, "payment_in_progress");
        }

        OneWalletClient.ProviderResponse resp;
        try {
            resp = client.authorize(cfg, deposit.getIntentId(), otp);
        } catch (OneWalletClient.ProviderTimeoutException e) {
            log.warn("onewallet otp: ref='{}' timed out — status poll will settle it", reference);
            Map<String, Object> view = statusView(deposit);
            view.put("unknownOutcome", true);
            return view;
        }
        if (!resp.ok()) {
            // Wrong/expired code etc. — provider code + message verbatim.
            throw OneWalletClient.providerException(resp);
        }
        applyIntentFields(deposit, resp.body());
        if ("succeeded".equals(deposit.getStatus())) {
            // Confirm by re-query before crediting, as everywhere else.
            requeryAndApply(cfg, deposit);
            return statusView(deposit);
        }
        deposits.save(deposit);
        return initView(deposit, resp.body(), OneWalletSupport.readNextAction(resp.body()));
    }

    // ─── Verify a number (pre-check, never prompts) ───────────────────────

    public Map<String, Object> verifyNumber(User user, HttpServletRequest request,
                                            Map<String, Object> req) {
        if (user == null) throw ApiException.unauthorized("UNAUTHORIZED", "Please log in first.");
        if (req == null) throw ApiException.badRequest("Enter a phone number.");
        requireMsportClient(request);
        depositPause.requireDepositsOpen();
        requireSelectedForCountry("GHS");
        OneWalletSettingsService.Resolved cfg = requireConfigured();

        String phone = OneWalletSupport.normaliseGhanaPhone(str(req.get("phone")));
        if (phone == null) {
            throw ApiException.badRequest("invalid_phone", "Enter a valid Ghana mobile number.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phone", phone);
        String network = OneWalletSupport.normaliseNetwork(str(req.get("network")));
        if (network != null) body.put("network", network);
        if (req.get("amount") != null) {
            try {
                body.put("amount_minor",
                        OneWalletSupport.toMinor(parseAmount(req.get("amount"))));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            }
            body.put("currency", "GHS");
        }
        OneWalletClient.ProviderResponse resp = client.verifyNumber(cfg, body);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        // Passthrough verbatim: verified / account_name / can_prompt / amount block.
        return resp.body();
    }

    // ─── Webhook (signature already verified by the controller) ───────────

    /**
     * Handle a signature-verified delivery. The body only identifies
     * the payment — credit requires a re-query confirming succeeded
     * with matching reference/currency. Dedupe on event id: an
     * already-processed event answers normally (200) and does nothing.
     * Throws only when handling could not complete, so One Wallet
     * retries and nothing is recorded as processed.
     */
    public void handleWebhook(Map<String, Object> event) {
        String eventId = str(event.get("id"));
        String type = str(event.get("type"));
        if (eventId != null && webhookEvents.existsById(eventId)) {
            log.info("onewallet webhook: event='{}' already processed — ignored", eventId);
            return;
        }

        Map<String, Object> data = asMap(event.get("data"));
        String reference = data == null ? null : str(data.get("reference"));
        String intentId = data == null ? null
                : firstNonBlank(str(data.get("intent_id")), str(data.get("id")));

        if (type != null && type.startsWith("payment_intent.")) {
            OneWalletDeposit deposit = null;
            if (reference != null) deposit = deposits.findById(reference).orElse(null);
            if (deposit == null && intentId != null) {
                deposit = deposits.findByIntentId(intentId).orElse(null);
            }
            if (deposit == null) {
                // Foreign/unknown payment: acknowledge so One Wallet
                // stops retrying an event we can never settle.
                log.warn("onewallet webhook: unknown reference='{}' intent='{}' — ignored",
                        reference, intentId);
            } else if (!deposit.isCredited()) {
                OneWalletSettingsService.Resolved cfg = settingsService.resolvedOrNull();
                if (cfg == null || !cfg.configured()) {
                    throw new IllegalStateException(
                            "One Wallet secret not configured — webhook cannot be re-queried.");
                }
                if (deposit.getIntentId() == null && intentId != null) {
                    deposit.setIntentId(intentId);
                    deposits.save(deposit);
                }
                log.info("onewallet webhook: ref='{}' event='{}' — re-querying",
                        deposit.getReference(), type);
                requeryAndApply(cfg, deposit);
                reference = deposit.getReference();
            }
        } else {
            // payout.paid / payout.failed and anything else: recorded
            // for audit; payouts are super-admin initiated and their
            // outcome is read from the provider response/dashboard.
            log.info("onewallet webhook: event='{}' type='{}' recorded", eventId, type);
        }

        if (eventId != null) {
            try {
                webhookEvents.save(new OneWalletWebhookEvent(
                        eventId, type, reference, Instant.now()));
            } catch (Exception e) {
                // Concurrent duplicate delivery won the insert race —
                // credit-once already held; answer 200.
                log.info("onewallet webhook: event='{}' dedupe insert raced — ignored", eventId);
            }
        }
    }

    // ─── Background reconcile (stuck-pending safety net) ──────────────────

    /**
     * A pending deposit must never strand the customer: the UI may be
     * dismissed while the prompt is live, so the server keeps
     * re-querying recent uncredited rows on its own — provider success
     * credits exactly once, unknown/manual_review keep waiting, rows
     * older than 72h stop being polled. Bounded per run.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void reconcilePendingDeposits() {
        OneWalletSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) return;
        List<OneWalletDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "unknown", "manual_review"),
                    Instant.now().minus(Duration.ofHours(72)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("onewallet reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        for (OneWalletDeposit deposit : rows) {
            try {
                requeryAndApply(cfg, deposit);
            } catch (Exception e) {
                log.warn("onewallet reconcile: ref='{}' re-query failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (!rows.isEmpty()) {
            log.info("onewallet reconcile: checked {} uncredited deposit(s)", rows.size());
        }
    }

    // ─── Super-admin passthroughs ─────────────────────────────────────────

    /** GET /v1/account with the saved key, verbatim. Read-only. */
    public Map<String, Object> testConnection() {
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        OneWalletClient.ProviderResponse resp = client.account(cfg);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    /** POST /v1/webhook_endpoints {url, events:["*"]}, verbatim. */
    public Map<String, Object> registerWebhook() {
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        OneWalletClient.ProviderResponse resp = client.registerWebhook(cfg, cfg.webhookUrl());
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        log.info("onewallet webhook registered for {}", cfg.webhookUrl());
        return resp.body();
    }

    public Map<String, Object> depositFee() {
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        OneWalletClient.ProviderResponse resp = client.depositFee(cfg);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    public Map<String, Object> withdrawalFee() {
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        OneWalletClient.ProviderResponse resp = client.withdrawalFee(cfg);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    /**
     * Super-admin payout. Ghana pays ONLY the saved MoMo payout
     * account (no destination is sent, whatever the caller supplied —
     * this cannot pay bettors). Nigeria pays the resolved,
     * name-confirmed bank destination in the request. A fresh
     * Idempotency-Key is minted unless the caller supplies one to
     * retry the same payout safely; the key used is returned.
     */
    public Map<String, Object> payout(Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter a payout amount.");
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        Long amountMinor = OneWalletSupport.longOrNull(
                firstNonNull(req.get("amountMinor"), req.get("amount_minor")));
        if ((amountMinor == null || amountMinor <= 0) && req.get("amount") != null) {
            // Panel sends major units; provider wants minor.
            amountMinor = OneWalletSupport.toMinor(parseAmount(req.get("amount")));
        }
        if (amountMinor == null || amountMinor <= 0) {
            throw ApiException.badRequest("invalid_amount",
                    "Enter a payout amount above zero.");
        }
        String currency = normaliseCurrency(str(req.get("currency")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount_minor", amountMinor);
        body.put("currency", currency);
        if ("NGN".equals(currency)) {
            Map<String, Object> destination = asMap(req.get("destination"));
            if (destination == null || destination.isEmpty()) {
                throw ApiException.badRequest(
                        "Resolve the Nigerian bank account first, then send the payout with its destination.");
            }
            body.put("destination", destination);
        }
        String idempotencyKey = firstNonBlank(
                str(req.get("idempotencyKey")), str(req.get("idempotency_key")),
                UUID.randomUUID().toString());
        OneWalletClient.ProviderResponse resp = client.createPayout(cfg, body, idempotencyKey);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        Map<String, Object> view = new LinkedHashMap<>(resp.body());
        view.put("idempotencyKey", idempotencyKey);
        log.info("onewallet payout: {} {} status='{}'",
                currency, amountMinor, str(resp.body().get("status")));
        return view;
    }

    public Map<String, Object> nigeriaBanks() {
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        OneWalletClient.ProviderResponse resp = client.nigeriaBanks(cfg);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    public Map<String, Object> banks(String country) {
        OneWalletSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        OneWalletClient.ProviderResponse resp = client.banks(cfg,
                country == null || country.isBlank() ? "NG" : country.trim().toUpperCase(Locale.ROOT));
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    public Map<String, Object> resolveNigeriaBank(Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter the bank and account number.");
        OneWalletSettingsService.Resolved cfg = requireConfigured();
        String bankCode = firstNonBlank(str(req.get("bankCode")), str(req.get("bank_code")));
        String accountNumber = firstNonBlank(
                str(req.get("accountNumber")), str(req.get("account_number")));
        if (bankCode == null || accountNumber == null) {
            throw ApiException.badRequest("Enter the bank and account number.");
        }
        OneWalletClient.ProviderResponse resp =
                client.resolveNigeriaBank(cfg, bankCode, accountNumber);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    /**
     * Refund request (guide §14): request-based, reviewed provider-side,
     * paid back in full (fee included) to the number that paid. The
     * provider call itself takes no API key; here it is super-admin
     * only so the endpoint cannot be used to probe references.
     */
    public Map<String, Object> requestRefund(Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter the payment reference and phone.");
        String providerRef = firstNonBlank(
                str(req.get("providerRef")), str(req.get("provider_ref")),
                str(req.get("reference")));
        String phone = str(req.get("phone"));
        if (providerRef == null || phone == null) {
            throw ApiException.badRequest("invalid_input",
                    "Enter the payment reference and the phone number that paid.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider_ref", providerRef);
        body.put("phone", phone);
        if (str(req.get("reason")) != null) body.put("reason", str(req.get("reason")));
        OneWalletClient.ProviderResponse resp =
                client.requestRefund(settingsService.resolvedOrNull(), body);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    public Map<String, Object> refundStatus(String refundId) {
        OneWalletClient.ProviderResponse resp =
                client.refundStatus(settingsService.resolvedOrNull(), refundId);
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        return resp.body();
    }

    // ─── Re-query / credit ────────────────────────────────────────────────

    /**
     * Re-query the intent (recovering a lost create by idempotent
     * replay first when needed) and apply the confirmed state.
     * Throws ApiException only when the re-query itself could not be
     * completed, so callers choose retry vs local state; a definitive
     * provider answer never throws.
     */
    void requeryAndApply(OneWalletSettingsService.Resolved cfg, OneWalletDeposit deposit) {
        ensureIntentId(cfg, deposit);
        if (deposit.getIntentId() == null) return;
        OneWalletClient.ProviderResponse resp;
        try {
            resp = client.getIntent(cfg, deposit.getIntentId());
        } catch (OneWalletClient.ProviderTimeoutException e) {
            throw new ApiException("One Wallet did not answer — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "ONEWALLET_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            log.warn("onewallet re-query: ref='{}' intent not found provider-side — keeping status='{}'",
                    deposit.getReference(), deposit.getStatus());
            return;
        }
        if (!resp.ok()) throw OneWalletClient.providerException(resp);
        applyConfirmedIntent(deposit, resp.body());
        deposits.save(deposit);
    }

    /**
     * Recover the intent id for a create whose response was lost by
     * replaying the stored body with the SAME Idempotency-Key — the
     * provider returns the stored response, never a second charge.
     */
    private void ensureIntentId(OneWalletSettingsService.Resolved cfg, OneWalletDeposit deposit) {
        if (deposit.getIntentId() != null || deposit.getCreateBody() == null) return;
        OneWalletClient.ProviderResponse resp;
        try {
            resp = client.replayCreate(cfg, deposit.getCreateBody(), deposit.getIdempotencyKey());
        } catch (OneWalletClient.ProviderTimeoutException e) {
            throw new ApiException("One Wallet did not answer — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "ONEWALLET_UNAVAILABLE");
        }
        if (!resp.ok()) {
            // Definitive refusal of the original create (e.g. it never
            // landed and validation now fails): record it, never retry
            // as a fresh payment.
            ApiException error = OneWalletClient.providerException(resp);
            markFailed(deposit, error.getCode(), error.getMessage());
            return;
        }
        applyIntentFields(deposit, resp.body());
        deposits.save(deposit);
    }

    /**
     * Apply a re-queried intent: succeeded credits the confirmed
     * merchant_amount once; failed records the provider reason;
     * unknown/manual_review/pending keep waiting. Reference and
     * currency must match the record, and the credit can never exceed
     * the requested amount (the excess-fee rule can only lower it).
     */
    void applyConfirmedIntent(OneWalletDeposit deposit, Map<String, Object> intent) {
        String providerStatus = str(intent.get("status"));
        if (providerStatus == null) return;
        applyIntentFields(deposit, intent);

        if ("succeeded".equals(deposit.getStatus()) && !deposit.isCredited()) {
            String ref = str(intent.get("reference"));
            if (ref != null && !ref.equals(deposit.getReference())) {
                log.error("onewallet credit refused: reference mismatch deposit='{}' provider='{}'",
                        deposit.getReference(), ref);
                deposit.setStatus("manual_review");
                deposit.setFailureCode("reference_mismatch");
                deposit.setFailureReason("Provider reference did not match the deposit — manual review required.");
                return;
            }
            String currency = str(intent.get("currency"));
            if (currency != null && !deposit.getCurrency().equalsIgnoreCase(currency)) {
                log.error("onewallet credit refused: currency='{}' ref='{}'",
                        currency, deposit.getReference());
                deposit.setStatus("manual_review");
                deposit.setFailureCode("currency_mismatch");
                deposit.setFailureReason("Provider currency did not match the deposit — manual review required.");
                return;
            }
            Long merchantMinor = OneWalletSupport.longOrNull(intent.get("merchant_amount"));
            if (merchantMinor == null) merchantMinor = deposit.getMerchantAmountMinor();
            if (merchantMinor == null || merchantMinor <= 0
                    || merchantMinor > deposit.getRequestedMinor()) {
                log.error("onewallet credit refused: merchant_amount='{}' requested={} ref='{}'",
                        merchantMinor, deposit.getRequestedMinor(), deposit.getReference());
                deposit.setStatus("manual_review");
                deposit.setFailureCode("amount_mismatch");
                deposit.setFailureReason("Provider amount did not match the deposit — manual review required.");
                return;
            }
            creditOnce(deposit, merchantMinor);
        }
        deposit.setUpdatedAt(Instant.now());
    }

    /** Credit the confirmed merchant_amount exactly once for this reference. */
    private void creditOnce(OneWalletDeposit deposit, long merchantMinor) {
        BigDecimal creditAmount = OneWalletSupport.toMajor(merchantMinor);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "onewallet");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", deposit.getCurrency());
        metadata.put("method", deposit.getMethod());
        if ("NGN".equals(deposit.getCurrency())) metadata.put("market", "ng");
        if (deposit.getPhone() != null) metadata.put("phone", deposit.getPhone());
        if (deposit.getIntentId() != null) metadata.put("intentId", deposit.getIntentId());
        metadata.put("requestedMinor", deposit.getRequestedMinor());
        metadata.put("merchantAmountMinor", merchantMinor);
        if (deposit.getFeeMinor() != null) metadata.put("feeMinor", deposit.getFeeMinor());
        if (deposit.getTotalMinor() != null) metadata.put("totalMinor", deposit.getTotalMinor());

        try {
            walletService.credit(deposit.getUserId(), creditAmount,
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("onewallet credit: {} {} credited userId='{}' ref='{}'",
                    deposit.getCurrency(), creditAmount,
                    deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("onewallet credit: ref='{}' already processed — skipping",
                    deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("succeeded");
        deposit.setMerchantAmountMinor(merchantMinor);
        deposit.setFailureCode(null);
        deposit.setFailureReason(null);

        // Referral commission, same as the other deposit paths:
        // idempotent per reference, failures never roll back the credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), creditAmount, deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("onewallet credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    /** Copy provider fields onto the row (no credit decision here). */
    private void applyIntentFields(OneWalletDeposit deposit, Map<String, Object> intent) {
        if (intent == null) return;
        String intentId = str(intent.get("id"));
        if (intentId != null) deposit.setIntentId(intentId);
        String providerStatus = str(intent.get("status"));
        if (providerStatus != null) {
            deposit.setProviderStatus(providerStatus);
            if (!deposit.isCredited()) {
                deposit.setStatus(OneWalletSupport.mapStatus(providerStatus));
            }
        }
        Long merchant = OneWalletSupport.longOrNull(intent.get("merchant_amount"));
        if (merchant != null) deposit.setMerchantAmountMinor(merchant);
        Long fee = OneWalletSupport.longOrNull(intent.get("fee_charged_to_customer"));
        if (fee != null) deposit.setFeeMinor(fee);
        Long total = OneWalletSupport.longOrNull(intent.get("amount"));
        if (total != null) deposit.setTotalMinor(total);
        OneWalletSupport.NextAction next = OneWalletSupport.readNextAction(intent);
        if (next.type() != null) deposit.setNextActionType(next.type());
        if (next.checkoutUrl() != null) deposit.setCheckoutUrl(next.checkoutUrl());
        if ("failed".equals(deposit.getStatus())) {
            deposit.setFailureCode(firstNonBlank(
                    str(intent.get("failure_code")), deposit.getFailureCode(), "payment_failed"));
            deposit.setFailureReason(firstNonBlank(
                    str(intent.get("failure_reason")), deposit.getFailureReason(),
                    "The payment failed. Please try again."));
        }
        deposit.setUpdatedAt(Instant.now());
    }

    // ─── Gates ────────────────────────────────────────────────────────────

    /** MSport-client scope: X-Client: msport / MSport origin / CrownBet origin. */
    private void requireMsportClient(HttpServletRequest request) {
        if (!MsportOrigin.isMsport(request) && !MsportOrigin.isCrownBet(request)) {
            throw ApiException.forbidden("ONEWALLET_MSPORT_ONLY",
                    "One Wallet deposits are only available on MSport.");
        }
    }

    /**
     * The selected-active-gateway gate. Ghana: ONEWALLET must be the
     * single active Ghana gateway. Nigeria has no gateway-select
     * mechanism on this backend, so the One Wallet master switch is
     * the Nigeria selection. Never silently substitutes another rail.
     */
    private void requireSelectedForCountry(String currency) {
        if ("GHS".equals(currency)) {
            ghanaGateway.requireOneWalletActive();
        } else if (!settingsService.nigeriaSelected()) {
            throw new ApiException(
                    "One Wallet deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GhanaGatewayService.GATEWAY_INACTIVE);
        }
    }

    /** Enabled + key configured, or a plain not-configured refusal. */
    private OneWalletSettingsService.Resolved requireConfigured() {
        OneWalletSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || !cfg.configured()) {
            throw new ApiException(
                    "One Wallet is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "ONEWALLET_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException(
                    "One Wallet deposits are currently unavailable — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "ONEWALLET_DISABLED");
        }
        return cfg;
    }

    private void checkAmountLimits(String currency, BigDecimal amount) {
        if ("GHS".equals(currency)) {
            BigDecimal min = platformSettings.current().getMinDepositGhs();
            if (min != null && amount.compareTo(min) < 0) {
                throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
            }
            if (amount.compareTo(OneWalletSupport.MAX_GHS) > 0) {
                throw ApiException.badRequest("amount_above_maximum",
                        "Maximum single deposit is GHS " + OneWalletSupport.MAX_GHS.toPlainString());
            }
        } else {
            BigDecimal stored = platformSettings.current().getMinDepositNgn();
            BigDecimal min = stored != null ? stored : minDepositNgnDefault;
            if (min != null && amount.compareTo(min) < 0) {
                throw ApiException.badRequest("Minimum deposit is NGN " + min.toPlainString());
            }
            if (amount.compareTo(OneWalletSupport.MAX_NGN) > 0) {
                throw ApiException.badRequest("amount_above_maximum",
                        "Maximum single deposit is NGN " + OneWalletSupport.MAX_NGN.toPlainString());
            }
        }
    }

    // ─── Views ────────────────────────────────────────────────────────────

    /**
     * Init / OTP next-step view. amountMinor is the TOTAL the customer
     * pays (requested + fee on top); requestedAmountMinor and
     * totalAmountMinor spell the same figures out unambiguously.
     * clientSecret is passed through from the provider response only —
     * it is never stored. nextAction carries the provider's raw
     * next_action object so new fields reach the frontend untouched.
     */
    private Map<String, Object> initView(OneWalletDeposit deposit,
                                         Map<String, Object> intent,
                                         OneWalletSupport.NextAction next) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("intentId", deposit.getIntentId());
        view.put("status", deposit.getStatus());
        view.put("providerStatus", deposit.getProviderStatus());
        view.put("nextActionType", next != null ? next.type() : deposit.getNextActionType());
        view.put("clientSecret", intent == null ? null : str(intent.get("client_secret")));
        view.put("checkoutUrl", next != null && next.checkoutUrl() != null
                ? next.checkoutUrl() : deposit.getCheckoutUrl());
        view.put("amountMinor", deposit.getTotalMinor());
        view.put("totalAmountMinor", deposit.getTotalMinor());
        view.put("requestedAmountMinor", deposit.getRequestedMinor());
        view.put("merchantAmountMinor", deposit.getMerchantAmountMinor());
        view.put("feeMinor", deposit.getFeeMinor());
        view.put("currency", deposit.getCurrency());
        view.put("method", deposit.getMethod());
        view.put("expiresAt", next == null ? null : next.expiresAt());
        view.put("ussdFallback", next == null ? null : next.ussdFallback());
        view.put("autoPrompt", next == null ? null : next.autoPrompt());
        view.put("promptSent", next == null ? null : next.promptSent());
        view.put("embedUrl", next == null ? null : next.embedUrl());
        view.put("nextAction", next == null ? null : next.nextAction());
        view.put("credited", deposit.isCredited());
        return view;
    }

    private Map<String, Object> statusView(OneWalletDeposit deposit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("intentId", deposit.getIntentId());
        view.put("status", deposit.getStatus());
        view.put("providerStatus", deposit.getProviderStatus());
        view.put("credited", deposit.isCredited());
        view.put("amountMinor", deposit.getTotalMinor());
        view.put("totalAmountMinor", deposit.getTotalMinor());
        view.put("requestedAmountMinor", deposit.getRequestedMinor());
        view.put("merchantAmountMinor", deposit.getMerchantAmountMinor());
        view.put("feeMinor", deposit.getFeeMinor());
        view.put("currency", deposit.getCurrency());
        view.put("method", deposit.getMethod());
        view.put("nextActionType", deposit.getNextActionType());
        view.put("checkoutUrl", deposit.getCheckoutUrl());
        view.put("failureCode", deposit.getFailureCode());
        view.put("failureReason", deposit.getFailureReason());
        return view;
    }

    // ─── Small helpers ────────────────────────────────────────────────────

    private OneWalletDeposit ownedDeposit(User user, String reference) {
        if (user == null) throw ApiException.unauthorized("UNAUTHORIZED", "Please log in first.");
        if (reference == null || reference.isBlank()) {
            throw ApiException.badRequest("Enter the deposit reference.");
        }
        OneWalletDeposit deposit = deposits.findById(reference.trim())
                .orElseThrow(() -> ApiException.notFound("Deposit not found."));
        if (!deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(OneWalletDeposit deposit, String code, String message) {
        if (deposit.isCredited()) return;
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureReason(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    private static String normaliseCurrency(String raw) {
        String currency = raw == null || raw.isBlank()
                ? "GHS" : raw.trim().toUpperCase(Locale.ROOT);
        if (!"GHS".equals(currency) && !"NGN".equals(currency)) {
            throw ApiException.badRequest("unsupported_currency",
                    "Only GHS and NGN deposits are supported.");
        }
        return currency;
    }

    private static String normaliseMethod(String raw, String currency) {
        String method = raw == null || raw.isBlank()
                ? ("NGN".equals(currency) ? "bank_transfer" : "mobile_money")
                : raw.trim().toLowerCase(Locale.ROOT);
        boolean valid = "GHS".equals(currency)
                ? ("mobile_money".equals(method) || "card".equals(method))
                : ("bank_transfer".equals(method) || "card".equals(method));
        if (!valid) {
            throw ApiException.badRequest("invalid_method_for_currency",
                    "That payment method is not available for " + currency + ".");
        }
        return method;
    }

    private static BigDecimal parseAmount(Object raw) {
        if (raw == null) throw ApiException.badRequest("Enter an amount.");
        try {
            return new BigDecimal(raw.toString().trim());
        } catch (Exception e) {
            throw ApiException.badRequest("Enter a valid amount.");
        }
    }

    private static String accountName(User user) {
        String first = user.getFirstName() == null ? "" : user.getFirstName().trim();
        String last = user.getLastName() == null ? "" : user.getLastName().trim();
        String name = (first + " " + last).trim();
        if (name.isEmpty()) return null;
        return name.length() > 128 ? name.substring(0, 128) : name;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        return raw instanceof Map ? (Map<String, Object>) raw : null;
    }

    /** SA pending list: uncredited intents still in flight, newest first. */
    public List<Map<String, Object>> pendingIntents() {
        return deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                        List.of("pending", "unknown", "manual_review"),
                        Instant.now().minus(Duration.ofDays(7)),
                        org.springframework.data.domain.PageRequest.of(0, 100))
                .stream().map(d -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("reference", d.getReference());
                    row.put("intentId", d.getIntentId());
                    row.put("currency", d.getCurrency());
                    row.put("method", d.getMethod());
                    row.put("status", d.getStatus());
                    row.put("merchantAmountMinor", d.getRequestedMinor());
                    row.put("amountMinor", d.getTotalMinor());
                    row.put("createdAt", d.getCreatedAt() == null ? null : d.getCreatedAt().toString());
                    return row;
                }).toList();
    }

    /** Guide §7 fee quote (estimate; provider quote on create is final). */
    public Map<String, Object> feeQuote(BigDecimal amount, String currencyRaw) {
        String currency = normaliseCurrency(currencyRaw);
        long requestedMinor = OneWalletSupport.toMinor(amount);
        // Ghana 1.5% instant / 2% next-day — quote the higher so the
        // customer total is never understated; Nigeria 2%.
        long feeMinor = Math.round(requestedMinor * 0.02);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("currency", currency);
        view.put("feePercent", 2);
        view.put("requestedMinor", requestedMinor);
        view.put("merchantAmountMinor", requestedMinor);
        view.put("feeMinor", feeMinor);
        view.put("totalMinor", requestedMinor + feeMinor);
        view.put("estimate", true);
        return view;
    }

    private static String str(Object value) {
        if (value == null) return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Object firstNonNull(Object... values) {
        for (Object value : values) {
            if (value != null) return value;
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }
}
