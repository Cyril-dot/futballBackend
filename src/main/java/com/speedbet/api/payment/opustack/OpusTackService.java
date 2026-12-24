package com.speedbet.api.payment.opustack;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.OpusTackSettingsService;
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
 * OpusTack Pay direct MoMo push deposits for CrownBet (Ghana GHS only).
 *
 * Flow: POST /v1/charge (amount in integer pesewas) sends the MoMo
 * approval prompt straight to the customer's phone — no hosted page,
 * no redirect. next_action is approve_prompt (customer approves on
 * the phone) or submit_otp (customer enters the OTP on our page,
 * forwarded via POST /v1/charge/submit_otp). OpusTack POSTs a signed
 * webhook (x-opustack-signature, HMAC-SHA512 over the raw body) and
 * the status endpoint polls; money only ever moves after an API
 * verify of the original reference confirms success with the exact
 * pesewa amount and GHS currency — the webhook body alone never
 * credits.
 *
 * Money rules:
 *  - the customer is credited the FULL GHS amount, no fee on top
 *    (provider fee/net on verify are audit only);
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata currency=GHS) — the central hook, so the
 *    CrownBet 50% first-deposit bonus and the withdrawal-gate deposit
 *    counting fire exactly as on every other rail, and replays 409
 *    instead of double-crediting;
 *  - a failed/reversed verify is NOT terminal: a late verified
 *    success still credits;
 *  - on a charge timeout the outcome is unknown — the pending row is
 *    kept and the original reference is verified, never re-charged
 *    (a second charge could double-charge the customer);
 *  - starting a deposit requires OpusTack to be the single active
 *    Ghana gateway (409 GATEWAY_INACTIVE otherwise) and the rail
 *    enabled with a secret; OTP, status, webhook and reconcile
 *    completion are never blocked by a gateway switch or the enabled
 *    flag, so in-flight money always credits.
 *
 * The merchant secret and OTPs are never logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpusTackService {

    private static final String REF_PREFIX = "cbop-";

    private final OpusTackSettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final OpusTackDepositRepository deposits;
    private final OpusTackClient client;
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
            throw ApiException.forbidden("OPUSTACK_CROWNBET_ONLY",
                    "OpusTack Pay deposits are only available on CrownBet.");
        }
        // Single-active Ghana gateway: new OpusTack deposits are
        // refused (409 GATEWAY_INACTIVE) while another rail is active.
        // OTP/status/webhook completion are never blocked, so in-flight
        // payments still credit after a switch.
        ghanaGateway.requireOpusTackActive();

        OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException("OpusTack Pay is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "OPUSTACK_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException("OpusTack Pay deposits are currently unavailable — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "OPUSTACK_DISABLED");
        }

        BigDecimal amount;
        long pesewas;
        try {
            amount = OpusTackSupport.exactAmount(parseAmount(req.get("amount")));
            pesewas = OpusTackSupport.toPesewas(amount);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (pesewas < OpusTackSupport.MIN_AMOUNT_PESEWAS) {
            throw ApiException.badRequest("Minimum deposit is GHS 1.00");
        }
        if (amount.compareTo(OpusTackSupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS " + OpusTackSupport.MAX_AMOUNT_GHS.toPlainString());
        }

        String phoneRaw = firstNonBlank(str(req.get("phone")), str(req.get("phone_number")),
                user.getPhone());
        String phone = OpusTackSupport.normaliseGhanaPhone(phoneRaw);
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }
        String networkRaw = firstNonBlank(str(req.get("network")), str(req.get("provider")));
        if (OpusTackSupport.networkInvalid(networkRaw)) {
            throw ApiException.badRequest("Choose a valid network: MTN, Telecel or AT.");
        }
        String network = OpusTackSupport.normaliseNetwork(networkRaw);
        if (network == null) network = OpusTackSupport.networkForPhone(phone);
        if (network == null) {
            throw ApiException.badRequest("Choose your mobile network: MTN, Telecel or AT.");
        }
        String email = OpusTackSupport.chargeEmail(user.getEmail(), phone);

        String reference = REF_PREFIX + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        OpusTackDeposit deposit = new OpusTackDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(amount);
        deposit.setAmountPesewas(pesewas);
        deposit.setPhone(phone);
        deposit.setNetwork(network);
        deposit.setEmail(email);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if the response is lost, the
        // webhook/poll still settles against this row.
        deposits.save(deposit);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("userId", user.getId().toString());
        metadata.put("source", "crownbet");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("amount", pesewas);
        body.put("phone", phone);
        body.put("network", network);
        body.put("currency", "GHS");
        body.put("reference", reference);
        body.put("callback_url", cfg.callbackUrl());
        body.put("metadata", metadata);

        OpusTackClient.Response resp;
        try {
            resp = client.charge(cfg.baseUrl(), cfg.secretKey(), body);
        } catch (OpusTackClient.TimeoutException e) {
            // Unknown outcome: the prompt may already be on the
            // customer's phone. Keep the pending row and hand back the
            // reference — the frontend polls the status endpoint, which
            // verifies this same reference. NEVER re-charge it.
            log.warn("opustack initiate: ref='{}' timed out — outcome unknown, verify will settle it",
                    reference);
            return chargeView(deposit, "approve_prompt", true);
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300) {
            String message = OpusTackClient.errorMessage(resp.body());
            markFailed(deposit, "provider_error_" + resp.status(),
                    message != null ? message
                            : "OpusTack Pay rejected the deposit (HTTP " + resp.status() + ").");
            log.warn("opustack initiate: ref='{}' provider status={}", reference, resp.status());
            throw OpusTackClient.providerApiException(resp.status(), message);
        }

        Map<String, Object> data = OpusTackClient.data(resp.body());
        String providerRef = str(data.get("reference"));
        if (providerRef != null && !providerRef.equals(reference)) {
            log.warn("opustack initiate: ref='{}' provider echoed different reference='{}' — keeping ours",
                    reference, providerRef);
        }
        String providerStatus = str(data.get("status"));
        String nextAction = OpusTackSupport.mapNextAction(str(data.get("next_action")));
        deposit.setProviderStatus(providerStatus);
        deposit.setNextAction(nextAction);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        log.info("opustack initiate: ref='{}' status='{}' nextAction='{}' amountGhs={} network={}",
                reference, providerStatus, nextAction, amount, network);

        if ("success".equals(OpusTackSupport.mapStatus(providerStatus))) {
            // Already settled provider-side: verify + credit now so the
            // customer is not left polling a finished payment.
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("opustack initiate: ref='{}' immediate verify failed: {}",
                        reference, e.getMessage());
            }
            return chargeView(deposit, null, false);
        }
        if ("failed".equals(OpusTackSupport.mapStatus(providerStatus))) {
            String message = OpusTackClient.errorMessage(resp.body());
            markFailed(deposit, "payment_failed",
                    message != null ? message : "The payment failed. Please try again.");
            return chargeView(deposit, null, false);
        }
        return chargeView(deposit, nextAction != null ? nextAction : "approve_prompt", false);
    }

    // ─── OTP submit (in-flight: never blocked by gateway switch) ─────────

    public Map<String, Object> submitOtp(User user, Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter the OTP code.");
        String reference = str(req.get("reference"));
        String otp = str(req.get("otp"));
        if (reference == null) throw ApiException.badRequest("Missing deposit reference.");
        if (otp == null) throw ApiException.badRequest("Enter the OTP code.");
        OpusTackDeposit deposit = ownedDeposit(user, reference);
        if (deposit.isCredited()) {
            return chargeView(deposit, null, false);
        }
        OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException("OpusTack Pay is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "OPUSTACK_NOT_CONFIGURED");
        }

        OpusTackClient.Response resp;
        try {
            resp = client.submitOtp(cfg.baseUrl(), cfg.secretKey(), reference, otp);
        } catch (OpusTackClient.TimeoutException e) {
            // Unknown outcome: the OTP may have been accepted. Keep the
            // row pending — status verify settles the truth. The OTP is
            // never logged and never re-submitted by us.
            log.warn("opustack otp: ref='{}' timed out — outcome unknown, verify will settle it",
                    reference);
            return chargeView(deposit, "approve_prompt", true);
        }

        if (resp.status() < 200 || resp.status() >= 300) {
            // e.g. a wrong/expired OTP: the deposit stays pending so
            // the customer can retry; the provider message is verbatim.
            String message = OpusTackClient.errorMessage(resp.body());
            deposit.setFailureCode("otp_rejected");
            deposit.setFailureMessage(message != null ? message
                    : "OpusTack Pay rejected the OTP (HTTP " + resp.status() + ").");
            deposit.setUpdatedAt(Instant.now());
            deposits.save(deposit);
            log.warn("opustack otp: ref='{}' provider status={}", reference, resp.status());
            throw OpusTackClient.providerApiException(resp.status(), message);
        }

        Map<String, Object> data = OpusTackClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        String nextAction = OpusTackSupport.mapNextAction(str(data.get("next_action")));
        deposit.setProviderStatus(providerStatus);
        deposit.setNextAction(nextAction);
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
        log.info("opustack otp: ref='{}' status='{}' nextAction='{}'",
                reference, providerStatus, nextAction);

        if ("success".equals(OpusTackSupport.mapStatus(providerStatus))) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("opustack otp: ref='{}' immediate verify failed: {}",
                        reference, e.getMessage());
            }
            return chargeView(deposit, null, false);
        }
        if ("failed".equals(OpusTackSupport.mapStatus(providerStatus))) {
            String message = OpusTackClient.errorMessage(resp.body());
            markFailed(deposit, "payment_failed",
                    message != null ? message : "The payment failed. Please try again.");
            return chargeView(deposit, null, false);
        }
        return chargeView(deposit, nextAction != null ? nextAction : "approve_prompt", false);
    }

    // ─── Status poll (verifies with the provider) ─────────────────────────

    public Map<String, Object> status(User user, String reference) {
        OpusTackDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()) {
            OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && cfg.secretKey() != null && !cfg.secretKey().isBlank()) {
                try {
                    verifyAndReconcile(cfg, deposit);
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("opustack status: ref='{}' verify failed: {}",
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
        OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) return;
        List<OpusTackDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "failed"),
                    Instant.now().minus(Duration.ofHours(24)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("opustack reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        for (OpusTackDeposit deposit : rows) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("opustack reconcile: ref='{}' verify failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (!rows.isEmpty()) {
            log.info("opustack reconcile: checked {} uncredited deposit(s)", rows.size());
        }
    }

    // ─── Webhook (signature already verified by the controller) ───────────

    /**
     * Handle a signature-verified webhook event
     * (charge.success / charge.failed / refund.processed / test.ping).
     * The body only identifies the reference — credit requires an API
     * verify confirming success with exact amount/currency. Returns
     * normally for every handled/ignored outcome (the controller
     * answers 200); throws only when verify itself could not be
     * completed, so OpusTack retries.
     */
    public void handleWebhook(Map<String, Object> event) {
        String type = firstNonBlank(str(event.get("event")), str(event.get("type")));
        if ("test.ping".equals(type)) {
            log.info("opustack webhook: test.ping received");
            return;
        }
        String reference = webhookReference(event);
        if (reference == null) {
            log.warn("opustack webhook: no reference in body event='{}' — ignored", type);
            return;
        }
        OpusTackDeposit deposit = deposits.findById(reference).orElse(null);
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so OpusTack stops
            // retrying an event we can never settle.
            log.warn("opustack webhook: unknown reference='{}' — ignored", reference);
            return;
        }
        if (deposit.isCredited() && !"refund.processed".equals(type)) {
            log.info("opustack webhook: ref='{}' already credited — ignored", reference);
            return;
        }
        OpusTackSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new IllegalStateException("OpusTack Pay secret not configured — webhook cannot be verified.");
        }
        log.info("opustack webhook: ref='{}' event='{}' — verifying with provider",
                reference, type);
        verifyAndReconcile(cfg, deposit);
        if ("refund.processed".equals(type) && deposit.isCredited()) {
            // A refund/reversal after credit never auto-debits the
            // wallet here — that is an owner decision, flagged loudly.
            log.error("opustack webhook: ref='{}' refund processed AFTER credit — manual review required",
                    reference);
        }
    }

    // ─── Verify / credit ──────────────────────────────────────────────────

    /**
     * GET /v1/transactions/verify/:reference and apply the result.
     * Throws ApiException only when verify could not be completed
     * (timeout/unreachable/5xx) so callers can choose retry vs local
     * state; a definitive provider answer never throws.
     */
    private void verifyAndReconcile(OpusTackSettingsService.Resolved cfg, OpusTackDeposit deposit) {
        OpusTackClient.Response resp;
        try {
            resp = client.verify(cfg.baseUrl(), cfg.secretKey(), deposit.getReference());
        } catch (OpusTackClient.TimeoutException e) {
            throw new ApiException("OpusTack Pay verify timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "OPUSTACK_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            // Provider has no record (yet) — e.g. a charge that never
            // landed. Keep the local state; never credit.
            log.warn("opustack verify: ref='{}' not found provider-side — keeping local status='{}'",
                    deposit.getReference(), deposit.getStatus());
            return;
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            log.warn("opustack verify: ref='{}' provider status={}",
                    deposit.getReference(), resp.status());
            throw OpusTackClient.providerApiException(resp.status(),
                    OpusTackClient.errorMessage(resp.body()));
        }

        Map<String, Object> data = OpusTackClient.data(resp.body());
        String providerStatus = str(data.get("status"));
        if (providerStatus == null) {
            log.warn("opustack verify: ref='{}' response has no status — keeping local state",
                    deposit.getReference());
            return;
        }
        String previousStatus = deposit.getStatus();
        deposit.setProviderStatus(providerStatus);
        String mapped = OpusTackSupport.mapStatus(providerStatus);
        if (!mapped.equals(previousStatus)) {
            log.info("opustack verify: ref='{}' status {} -> {} (provider='{}')",
                    deposit.getReference(), previousStatus, mapped, providerStatus);
        }

        switch (mapped) {
            case "success" -> creditIfMatches(deposit, data);
            case "failed" -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("failed");
                    deposit.setFailureCode("reversed".equalsIgnoreCase(providerStatus)
                            ? "payment_reversed" : "payment_failed");
                    deposit.setFailureMessage(firstNonBlank(
                            OpusTackClient.errorMessage(data),
                            OpusTackClient.errorMessage(resp.body()),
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
     * verified reference, exact pesewa amount and GHS currency against
     * the record. A mismatch never credits. Works from any prior
     * state (incl. failed — late confirmation). Provider fee/net are
     * audit only; the customer always gets the full gross.
     */
    private void creditIfMatches(OpusTackDeposit deposit, Map<String, Object> data) {
        if (deposit.isCredited()) {
            deposit.setStatus("success");
            return;
        }
        String ref = str(data.get("reference"));
        if (ref != null && !ref.equals(deposit.getReference())) {
            log.error("opustack credit refused: reference mismatch deposit='{}' provider='{}'",
                    deposit.getReference(), ref);
            return;
        }
        String currency = str(data.get("currency"));
        if (currency == null || !"GHS".equalsIgnoreCase(currency)) {
            log.error("opustack credit refused: currency='{}' ref='{}'",
                    currency, deposit.getReference());
            deposit.setStatus("failed");
            deposit.setFailureCode("currency_mismatch");
            deposit.setFailureMessage("Provider currency did not match the deposit — manual review required.");
            return;
        }
        if (!OpusTackSupport.amountMatches(data.get("amount"), deposit.getAmountPesewas())) {
            log.error("opustack credit refused: amount mismatch ref='{}' recordedPesewas={} provider='{}'",
                    deposit.getReference(), deposit.getAmountPesewas(), data.get("amount"));
            deposit.setStatus("failed");
            deposit.setFailureCode("amount_mismatch");
            deposit.setFailureMessage("Provider amount did not match the deposit — manual review required.");
            return;
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "opustack");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", "GHS");
        metadata.put("phone", deposit.getPhone() == null ? "" : deposit.getPhone());
        metadata.put("network", deposit.getNetwork() == null ? "" : deposit.getNetwork());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("opustack credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("opustack credit: ref='{}' already processed — skipping", deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("success");
        deposit.setProviderStatus("success");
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
            log.error("opustack credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private OpusTackDeposit ownedDeposit(User user, String reference) {
        OpusTackDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(OpusTackDeposit deposit, String code, String message) {
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Contract view for initiate/OTP: {reference, status, nextAction}. */
    private Map<String, Object> chargeView(OpusTackDeposit deposit, String nextAction,
                                           boolean unknownOutcome) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("nextAction", nextAction);
        if (unknownOutcome) view.put("unknownOutcome", true);
        if (deposit.getFailureMessage() != null) {
            view.put("failureMessage", deposit.getFailureMessage());
        }
        return view;
    }

    /** Contract view for status: {reference, status, credited, amount, failureMessage}. */
    private Map<String, Object> statusView(OpusTackDeposit deposit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("credited", deposit.isCredited());
        view.put("amount", deposit.getAmountGhs());
        view.put("failureMessage", deposit.getFailureMessage());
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
