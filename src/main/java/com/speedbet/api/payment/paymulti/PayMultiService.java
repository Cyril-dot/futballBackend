package com.speedbet.api.payment.paymulti;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.PayMultiSettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.user.User;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PayMultiGateway deposits for CrownBet (Ghana MoMo only — the Nigeria
 * corridor is paused provider-side and is not built here).
 *
 * Money rules:
 *  - amounts go to PayMulti as INTEGER pesewas; the customer is credited
 *    the FULL GHS amount (the 13% fee is merchant-side, never deducted);
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata currency=GHS) — the central hook, so the CrownBet
 *    50% first-deposit bonus fires exactly as on every other rail, and
 *    replays 409 instead of double-crediting;
 *  - a failed/canceled deposit is NOT terminal: PayMulti can confirm late
 *    (payment.succeeded after payment.failed) and that still credits;
 *  - the amount credited is always the recorded deposit amount, and only
 *    after the provider's amount/currency/reference are checked against
 *    the record — a mismatched confirmation never credits.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayMultiService {

    private static final Duration PROVIDER_TIMEOUT = Duration.ofSeconds(30);
    private static final String REF_PREFIX = "cbpm-";

    private final PayMultiSettingsService settingsService;
    private final PayMultiDepositRepository deposits;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper objectMapper;

    // ─── Deposit initiation ───────────────────────────────────────────────

    public Map<String, Object> initiateDeposit(User user, HttpServletRequest request,
                                               Map<String, Object> req) {
        if (req == null) throw ApiException.badRequest("Enter an amount, network and phone number.");
        // CrownBet scope: stamped crown_bet account, phone-only account
        // (CrownBet by construction — same test as the first-deposit
        // bonus), or a request from the CrownBet origin.
        boolean crownBet = user.isCrownBet() || user.getEmail() == null
                || MsportOrigin.isCrownBet(request);
        if (!crownBet) {
            throw ApiException.forbidden("PAYMULTI_CROWNBET_ONLY",
                    "PayMulti deposits are only available on CrownBet.");
        }

        PayMultiSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException("PayMulti is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYMULTI_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException("PayMulti deposits are currently unavailable — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYMULTI_DISABLED");
        }

        BigDecimal amount = parseAmount(req.get("amount"));
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (amount.compareTo(PayMultiSupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS " + PayMultiSupport.MAX_AMOUNT_GHS.toPlainString());
        }
        long pesewas;
        try {
            pesewas = PayMultiSupport.toPesewas(amount);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }

        String network = PayMultiSupport.normaliseNetwork(
                req.get("network") == null ? null : req.get("network").toString());
        if (network == null) {
            throw ApiException.badRequest("Choose a network: MTN, Telecel, AirtelTigo or G-Money.");
        }
        String phone = PayMultiSupport.normaliseGhanaPhone(
                req.get("phone") == null ? null : req.get("phone").toString());
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }

        String reference = buildReference(user.getId());
        Instant now = Instant.now();
        PayMultiDeposit deposit = new PayMultiDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(PayMultiSupport.fromPesewas(pesewas));
        deposit.setAmountPesewas(pesewas);
        deposit.setNetwork(network);
        deposit.setPhone(phone);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if the response is lost, the
        // webhook/poll still settles against this row.
        deposits.save(deposit);

        Map<String, Object> customer = new LinkedHashMap<>();
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            customer.put("email", user.getEmail());
        }
        customer.put("phone", phone);

        Map<String, Object> paymentMethod = new LinkedHashMap<>();
        paymentMethod.put("type", "mobile_money");
        paymentMethod.put("network", network);
        paymentMethod.put("phone", phone);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", pesewas);
        body.put("currency", "GHS");
        body.put("reference", reference);
        body.put("customer", customer);
        body.put("payment_method", paymentMethod);

        ProviderResponse resp;
        try {
            resp = callProvider(cfg, "POST", "/payments", body, reference);
        } catch (ApiException e) {
            // Network/timeout: the charge may still exist provider-side.
            // Mark failed (not terminal — a late webhook success credits).
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300) {
            String code = providerErrorCode(resp.body());
            String message = providerErrorMessage(resp.body());
            markFailed(deposit, code != null ? code : "provider_error",
                    message != null ? message : "PayMulti rejected the deposit (HTTP " + resp.status() + ").");
            log.warn("paymulti initiate: ref='{}' provider status={} code='{}'",
                    reference, resp.status(), code);
            if (resp.status() >= 400 && resp.status() < 500) {
                throw ApiException.badRequest(code != null ? code : "PAYMULTI_REJECTED",
                        message != null ? message : "Payment was rejected. Please check your details and try again.");
            }
            throw new ApiException(message != null ? message : "PayMulti is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, code != null ? code : "PAYMULTI_UNAVAILABLE");
        }

        Map<String, Object> payment = unwrapPayment(resp.body());
        applyProviderPayment(deposit, payment);
        deposits.save(deposit);

        log.info("paymulti initiate: ref='{}' paymentId='{}' status='{}' amountGhs={} network='{}'",
                reference, deposit.getPaymentId(), deposit.getStatus(),
                deposit.getAmountGhs(), network);
        return depositView(deposit, payment);
    }

    // ─── OTP ──────────────────────────────────────────────────────────────

    public Map<String, Object> submitOtp(User user, String reference, Map<String, Object> req) {
        PayMultiDeposit deposit = ownedDeposit(user, reference);
        if (deposit.getPaymentId() == null || deposit.getPaymentId().isBlank()) {
            throw ApiException.badRequest("This deposit has no PayMulti payment to confirm yet.");
        }
        boolean resend = req != null && Boolean.TRUE.equals(req.get("resend"));
        String otp = req == null || req.get("otp") == null ? null : req.get("otp").toString().trim();
        if (!resend && (otp == null || otp.isBlank())) {
            throw ApiException.badRequest("Enter the OTP sent to your phone.");
        }

        PayMultiSettingsService.Resolved cfg = requireConfig();
        Map<String, Object> body = resend ? Map.of("resend", true) : Map.of("otp", otp);
        ProviderResponse resp = callProvider(cfg, "POST",
                "/payments/" + deposit.getPaymentId() + "/otp", body, null);

        if (resp.status() < 200 || resp.status() >= 300) {
            String code = providerErrorCode(resp.body());
            String message = providerErrorMessage(resp.body());
            log.warn("paymulti otp: ref='{}' provider status={} code='{}'", reference, resp.status(), code);
            // A rejected OTP does not fail the deposit — the customer can retry.
            throw ApiException.badRequest(code != null ? code : "otp_rejected",
                    message != null ? message : "The OTP was rejected. Please check the code and try again.");
        }

        Map<String, Object> payment = unwrapPayment(resp.body());
        reconcile(deposit, payment);
        return depositView(deposit, payment);
    }

    // ─── Status poll (reconciles with the provider) ───────────────────────

    public Map<String, Object> status(User user, String reference) {
        PayMultiDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()
                && deposit.getPaymentId() != null && !deposit.getPaymentId().isBlank()) {
            PayMultiSettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && cfg.secretKey() != null && !cfg.secretKey().isBlank()) {
                try {
                    ProviderResponse resp = callProvider(cfg, "GET",
                            "/payments/" + deposit.getPaymentId(), null, null);
                    if (resp.status() >= 200 && resp.status() < 300) {
                        reconcile(deposit, unwrapPayment(resp.body()));
                    } else {
                        log.warn("paymulti status: ref='{}' provider status={} — returning local status",
                                reference, resp.status());
                    }
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("paymulti status: ref='{}' reconcile failed: {}", reference, e.getMessage());
                }
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        if ("failed".equals(deposit.getStatus())) {
            view.put("failureCode", deposit.getFailureCode());
            view.put("failureMessage", deposit.getFailureMessage());
        }
        return view;
    }

    // ─── Webhook ──────────────────────────────────────────────────────────

    /**
     * Handle a signature-verified webhook event. Returns normally for
     * every handled/ignored outcome (the controller answers 2xx); money
     * only moves on a verified payment.succeeded whose reference, amount
     * and currency match the recorded deposit.
     */
    public void handleWebhookEvent(String eventId, Map<String, Object> event) {
        String type = event.get("type") == null ? "" : event.get("type").toString();
        Map<String, Object> payment = webhookPayment(event);
        if (payment == null) {
            log.warn("paymulti webhook: event='{}' type='{}' has no payment object — ignored", eventId, type);
            return;
        }
        String reference = str(payment.get("reference"));
        String paymentId = str(payment.get("id"));

        PayMultiDeposit deposit = null;
        if (reference != null && !reference.isBlank()) {
            deposit = deposits.findById(reference).orElse(null);
        }
        if (deposit == null && paymentId != null && !paymentId.isBlank()) {
            deposit = deposits.findByPaymentId(paymentId).orElse(null);
        }
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so PayMulti stops
            // retrying an event we can never settle (AkwaPay practice).
            log.warn("paymulti webhook: unknown reference='{}' paymentId='{}' type='{}' — ignored",
                    reference, paymentId, type);
            return;
        }

        if (eventId != null && eventId.equals(deposit.getLastEventId())) {
            log.info("paymulti webhook: duplicate event='{}' ref='{}' — ignored",
                    eventId, deposit.getReference());
            return;
        }

        switch (type) {
            case "payment.succeeded" -> {
                if (deposit.getPaymentId() == null && paymentId != null) {
                    deposit.setPaymentId(paymentId);
                }
                creditIfMatches(deposit, payment);
            }
            case "payment.failed", "payment.canceled" -> {
                if (!deposit.isCredited()) {
                    String code = failureCodeOf(payment);
                    markFailed(deposit,
                            code != null ? code : ("payment.canceled".equals(type) ? "canceled" : "payment_failed"),
                            failureMessageOf(payment));
                    deposit.setProviderStatus(str(payment.get("status")));
                }
            }
            case "payment.reversed", "payment.refunded" -> {
                // No automatic debit: flag the deposit and log loudly for
                // manual review (there is no existing reversal pattern on
                // this backend to mirror).
                log.error("paymulti webhook: {} ref='{}' paymentId='{}' credited={} amountGhs={} "
                                + "— flagged for manual review, no automatic debit",
                        type, deposit.getReference(), paymentId,
                        deposit.isCredited(), deposit.getAmountGhs());
                deposit.setProviderStatus(str(payment.get("status")));
                if (!deposit.isCredited()) {
                    markFailed(deposit,
                            "payment.reversed".equals(type) ? "payment_reversed" : "payment_refunded",
                            "The payment was " + ("payment.reversed".equals(type) ? "reversed" : "refunded") + ".");
                } else {
                    deposit.setFailureCode(
                            "payment.reversed".equals(type) ? "payment_reversed" : "payment_refunded");
                    deposit.setFailureMessage("Credited deposit was later "
                            + ("payment.reversed".equals(type) ? "reversed" : "refunded")
                            + " — manual review required.");
                }
            }
            default -> log.info("paymulti webhook: ignoring type='{}' ref='{}'", type, deposit.getReference());
        }

        if (eventId != null) deposit.setLastEventId(eventId);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    // ─── Reconcile / credit ───────────────────────────────────────────────

    /** Apply a provider payment snapshot (create/OTP/poll) to the deposit, crediting on success. */
    private void reconcile(PayMultiDeposit deposit, Map<String, Object> payment) {
        if (payment == null || payment.isEmpty()) return;
        String providerStatus = str(payment.get("status"));
        if (providerStatus == null) return;
        deposit.setProviderStatus(providerStatus);
        String paymentId = str(payment.get("id"));
        if (deposit.getPaymentId() == null && paymentId != null) {
            deposit.setPaymentId(paymentId);
        }

        if ("succeeded".equalsIgnoreCase(providerStatus)) {
            creditIfMatches(deposit, payment);
        } else if (PayMultiSupport.isFailureStatus(providerStatus)) {
            if (!deposit.isCredited()) {
                String code = failureCodeOf(payment);
                markFailed(deposit, code != null ? code : providerStatus.toLowerCase(),
                        failureMessageOf(payment));
            }
        } else if (!deposit.isCredited()) {
            deposit.setStatus(PayMultiSupport.mapStatus(providerStatus));
            deposit.setFailureCode(null);
            deposit.setFailureMessage(null);
        }
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /**
     * Credit the FULL recorded amount exactly once, after checking the
     * provider's reference/amount/currency against the record. A mismatch
     * never credits. Works from any prior state (incl. failed — late
     * confirmation).
     */
    private void creditIfMatches(PayMultiDeposit deposit, Map<String, Object> payment) {
        if (deposit.isCredited()) {
            deposit.setStatus("succeeded");
            return;
        }
        String ref = str(payment.get("reference"));
        if (ref != null && !ref.equals(deposit.getReference())) {
            log.error("paymulti credit refused: reference mismatch deposit='{}' provider='{}'",
                    deposit.getReference(), ref);
            return;
        }
        String currency = str(payment.get("currency"));
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) {
            log.error("paymulti credit refused: currency='{}' ref='{}'", currency, deposit.getReference());
            return;
        }
        Long providerPesewas = longOf(payment.get("amount"));
        if (providerPesewas != null && providerPesewas != deposit.getAmountPesewas()) {
            log.error("paymulti credit refused: amount mismatch ref='{}' recorded={} pesewas provider={} pesewas",
                    deposit.getReference(), deposit.getAmountPesewas(), providerPesewas);
            deposit.setFailureCode("amount_mismatch");
            deposit.setFailureMessage("Provider amount did not match the deposit — manual review required.");
            return;
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "paymulti");
        metadata.put("reference", deposit.getReference());
        metadata.put("paymentId", deposit.getPaymentId() == null ? "" : deposit.getPaymentId());
        metadata.put("currency", "GHS");
        metadata.put("network", deposit.getNetwork() == null ? "" : deposit.getNetwork());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("paymulti credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing webhook/poll — exactly-once held.
            log.warn("paymulti credit: ref='{}' already processed — skipping", deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("succeeded");
        deposit.setProviderStatus("succeeded");
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);

        // Referral commission, same as the AkwaPay deposit path:
        // idempotent per reference, failures never roll back the credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), deposit.getAmountGhs(), deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("paymulti credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    // ─── Provider HTTP ────────────────────────────────────────────────────

    private record ProviderResponse(int status, Map<String, Object> body) {
    }

    private ProviderResponse callProvider(PayMultiSettingsService.Resolved cfg, String method,
                                          String path, Map<String, Object> body,
                                          String idempotencyKey) {
        try {
            WebClient.RequestHeadersSpec<?> spec;
            if ("POST".equals(method)) {
                WebClient.RequestBodySpec post = webClientBuilder.build()
                        .post().uri(cfg.baseUrl() + path)
                        .header("Authorization", "Bearer " + cfg.secretKey())
                        .header("Content-Type", "application/json");
                if (idempotencyKey != null) {
                    post = post.header("Idempotency-Key", idempotencyKey);
                }
                spec = post.bodyValue(body == null ? Map.of() : body);
            } else {
                spec = webClientBuilder.build()
                        .get().uri(cfg.baseUrl() + path)
                        .header("Authorization", "Bearer " + cfg.secretKey());
            }
            var exchange = spec
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(b -> Map.entry(resp.statusCode().value(), b)))
                    .timeout(PROVIDER_TIMEOUT)
                    .block();
            if (exchange == null) {
                throw new ApiException("PayMulti returned an empty response.",
                        HttpStatus.BAD_GATEWAY, "PAYMULTI_UNAVAILABLE");
            }
            Map<String, Object> parsed = Map.of();
            String raw = exchange.getValue();
            if (raw != null && !raw.isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = objectMapper.readValue(raw, Map.class);
                    if (m != null) parsed = m;
                } catch (Exception parseEx) {
                    log.warn("paymulti provider: non-JSON body status={} path='{}'", exchange.getKey(), path);
                }
            }
            return new ProviderResponse(exchange.getKey(), parsed);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("paymulti provider: {} {} unreachable: {}", method, path, e.getMessage());
            throw new ApiException("PayMulti is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "PAYMULTI_UNAVAILABLE");
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private PayMultiSettingsService.Resolved requireConfig() {
        PayMultiSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException("PayMulti is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "PAYMULTI_NOT_CONFIGURED");
        }
        return cfg;
    }

    private PayMultiDeposit ownedDeposit(User user, String reference) {
        PayMultiDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(PayMultiDeposit deposit, String code, String message) {
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    /** Create-response snapshot: store paymentId/status without crediting (prompt still in flight). */
    private void applyProviderPayment(PayMultiDeposit deposit, Map<String, Object> payment) {
        if (payment == null) return;
        String paymentId = str(payment.get("id"));
        if (paymentId != null) deposit.setPaymentId(paymentId);
        String providerStatus = str(payment.get("status"));
        if (providerStatus != null) {
            deposit.setProviderStatus(providerStatus);
            if ("succeeded".equalsIgnoreCase(providerStatus)) {
                creditIfMatches(deposit, payment);
            } else if (PayMultiSupport.isFailureStatus(providerStatus)) {
                String code = failureCodeOf(payment);
                deposit.setStatus("failed");
                deposit.setFailureCode(code != null ? code : providerStatus.toLowerCase());
                deposit.setFailureMessage(failureMessageOf(payment));
            } else {
                deposit.setStatus(PayMultiSupport.mapStatus(providerStatus));
            }
        }
        deposit.setUpdatedAt(Instant.now());
    }

    /** Contract view for initiate/OTP: {reference, paymentId, status, nextAction}. */
    private Map<String, Object> depositView(PayMultiDeposit deposit, Map<String, Object> payment) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("paymentId", deposit.getPaymentId());
        view.put("status", deposit.getStatus());
        view.put("nextAction", nextAction(payment));
        return view;
    }

    private static Map<String, Object> nextAction(Map<String, Object> payment) {
        if (payment == null) return null;
        Object na = payment.get("next_action");
        if (na == null) na = payment.get("nextAction");
        if (na instanceof Map<?, ?> m && m.get("type") != null) {
            return Map.of("type", m.get("type").toString());
        }
        if (na instanceof String s && !s.isBlank()) {
            return Map.of("type", s);
        }
        return null;
    }

    /** Payment object from a provider body, unwrapping a {data: {...}} envelope when present. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> unwrapPayment(Map<String, Object> body) {
        if (body == null) return Map.of();
        Object data = body.get("data");
        if (data instanceof Map<?, ?> m
                && (m.containsKey("id") || m.containsKey("status") || m.containsKey("reference"))) {
            return (Map<String, Object>) m;
        }
        return body;
    }

    /** Webhook payment snapshot: data.object, falling back to data itself. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> webhookPayment(Map<String, Object> event) {
        Object data = event.get("data");
        if (data instanceof Map<?, ?> dataMap) {
            Object object = dataMap.get("object");
            if (object instanceof Map<?, ?> objectMap) {
                return (Map<String, Object>) objectMap;
            }
            return (Map<String, Object>) dataMap;
        }
        return null;
    }

    private static String providerErrorCode(Map<String, Object> body) {
        Object error = body == null ? null : body.get("error");
        if (error instanceof Map<?, ?> m && m.get("code") != null) {
            return m.get("code").toString();
        }
        return null;
    }

    private static String providerErrorMessage(Map<String, Object> body) {
        Object error = body == null ? null : body.get("error");
        if (error instanceof Map<?, ?> m && m.get("message") != null) {
            String msg = m.get("message").toString().trim();
            return msg.isBlank() ? null : msg;
        }
        return null;
    }

    /** Failure code from a payment snapshot (failure_code / last_payment_error.code / error.code). */
    private static String failureCodeOf(Map<String, Object> payment) {
        String code = str(payment.get("failure_code"));
        if (code != null) return code;
        for (String key : new String[]{"last_payment_error", "error", "failure"}) {
            Object nested = payment.get(key);
            if (nested instanceof Map<?, ?> m && m.get("code") != null) {
                return m.get("code").toString();
            }
        }
        return null;
    }

    private static String failureMessageOf(Map<String, Object> payment) {
        String message = str(payment.get("failure_message"));
        if (message != null) return message;
        for (String key : new String[]{"last_payment_error", "error", "failure"}) {
            Object nested = payment.get(key);
            if (nested instanceof Map<?, ?> m && m.get("message") != null) {
                return m.get("message").toString();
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

    private static Long longOf(Object value) {
        if (value == null) return null;
        try {
            return new BigDecimal(value.toString().trim()).longValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    private String buildReference(UUID userId) {
        String nonce = Long.toHexString(System.nanoTime() & 0xFFFFFFFFL);
        return REF_PREFIX + userId.toString().replace("-", "")
                + "-" + String.format("%8s", nonce).replace(' ', '0');
    }
}
