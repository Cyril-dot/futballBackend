package com.speedbet.api.payment.velora;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.superadmin.VeloraSettingsService;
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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Velora hosted OTP checkout deposits for CrownBet (Ghana GHS only).
 *
 * Flow: POST /payments/initialize/ returns a hosted checkout_url; the
 * customer enters the MoMo OTP on Velora's page; Velora redirects the
 * browser to the callback_url and POSTs a signed payment.succeeded
 * callback. Money only ever moves after an API verify of the original
 * reference confirms success with matching amount and currency — the
 * callback body alone never credits.
 *
 * Money rules:
 *  - the customer is credited the FULL GHS amount, no fee on top;
 *  - credit goes through WalletService.credit(DEPOSIT, providerRef =
 *    reference, metadata currency=GHS) — the central hook, so the
 *    CrownBet 50% first-deposit bonus and the withdrawal-gate deposit
 *    counting fire exactly as on every other rail, and replays 409
 *    instead of double-crediting;
 *  - a failed verify is NOT terminal: a late verified success still
 *    credits;
 *  - on an initialize timeout the outcome is unknown — the pending row
 *    is kept and the original reference is verified, never re-POSTed
 *    (a second initialize could double-charge the customer).
 *
 * The merchant secret, OTPs and PINs are never logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VeloraService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration INITIALIZE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private static final String REF_PREFIX = "cbvl-";

    private final VeloraSettingsService settingsService;
    private final GhanaGatewayService ghanaGateway;
    private final VeloraDepositRepository deposits;
    private final WalletService walletService;
    private final ReferralService referralService;
    private final PlatformSettingsService platformSettings;
    private final ObjectMapper objectMapper;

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
            throw ApiException.forbidden("VELORA_CROWNBET_ONLY",
                    "Velora deposits are only available on CrownBet.");
        }
        // Single-active Ghana gateway: Velora deposits are refused
        // (409 GATEWAY_INACTIVE) while AkwaPay is active. Status and
        // callback completion are never blocked, so in-flight
        // payments still credit after a switch.
        ghanaGateway.requireVeloraActive();

        VeloraSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()
                || cfg.approvedDomain() == null || cfg.approvedDomain().isBlank()) {
            throw new ApiException("Velora is not configured yet — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "VELORA_NOT_CONFIGURED");
        }
        if (!cfg.enabled()) {
            throw new ApiException("Velora deposits are currently unavailable — please use another deposit method.",
                    HttpStatus.SERVICE_UNAVAILABLE, "VELORA_DISABLED");
        }

        BigDecimal amount;
        try {
            amount = VeloraSupport.exactAmount(parseAmount(req.get("amount")));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        BigDecimal min = platformSettings.current().getMinDepositGhs();
        if (min != null && amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum deposit is GHS " + min.toPlainString());
        }
        if (amount.compareTo(VeloraSupport.MAX_AMOUNT_GHS) > 0) {
            throw ApiException.badRequest("amount_too_large",
                    "Maximum mobile money deposit is GHS " + VeloraSupport.MAX_AMOUNT_GHS.toPlainString());
        }

        String phoneRaw = firstNonBlank(str(req.get("phone")), str(req.get("phone_number")),
                user.getPhone());
        String phone = VeloraSupport.normaliseGhanaPhone(phoneRaw);
        if (phone == null) {
            throw ApiException.badRequest("Enter a valid Ghana mobile number.");
        }
        String name = firstNonBlank(str(req.get("name")), str(req.get("customer_name")),
                str(req.get("customerName")), accountName(user));
        if (name == null) name = "CrownBet Customer";
        if (name.length() > 128) name = name.substring(0, 128);

        String reference = buildReference(user.getId());
        Instant now = Instant.now();
        VeloraDeposit deposit = new VeloraDeposit();
        deposit.setReference(reference);
        deposit.setUserId(user.getId());
        deposit.setAmountGhs(amount);
        deposit.setPhone(phone);
        deposit.setCustomerName(name);
        deposit.setStatus("pending");
        deposit.setCreatedAt(now);
        deposit.setUpdatedAt(now);
        // Record BEFORE the provider call: if the response is lost, the
        // callback/poll still settles against this row.
        deposits.save(deposit);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", reference);
        body.put("amount", VeloraSupport.formatAmount(amount));
        body.put("currency", "GHS");
        // Velora guide: domain is the full origin WITH https://
        // (e.g. "https://www.crownnbet.site"), matching the whitelist
        // entries exactly. The stored approved domain is a bare host.
        body.put("domain", "https://" + cfg.approvedDomain());
        body.put("phone_number", phone);
        body.put("customer_name", name);
        body.put("callback_url", cfg.callbackUrl());

        ProviderResponse resp;
        try {
            resp = callProvider(cfg, "POST", "/payments/initialize/", body, INITIALIZE_TIMEOUT);
        } catch (ProviderTimeoutException e) {
            // Unknown outcome: the checkout may exist provider-side. Keep
            // the pending row and hand back the reference — the frontend
            // polls the status endpoint, which verifies this same
            // reference. NEVER re-POST initialize for it.
            log.warn("velora initiate: ref='{}' timed out — outcome unknown, verify will settle it",
                    reference);
            return unknownOutcomeView(deposit);
        } catch (ApiException e) {
            markFailed(deposit, "provider_unreachable", e.getMessage());
            throw e;
        }

        if (resp.status() < 200 || resp.status() >= 300) {
            String message = providerErrorMessage(resp.body());
            markFailed(deposit, "provider_error_" + resp.status(),
                    message != null ? message
                            : "Velora rejected the deposit (HTTP " + resp.status() + ").");
            log.warn("velora initiate: ref='{}' provider status={}", reference, resp.status());
            throw providerApiException(resp.status(), message);
        }

        Map<String, Object> payment = unwrap(resp.body());
        String checkoutUrl = firstNonBlank(str(payment.get("checkout_url")),
                str(payment.get("checkoutUrl")));
        String providerStatus = str(payment.get("status"));
        deposit.setProviderStatus(providerStatus);
        if (checkoutUrl != null) deposit.setCheckoutUrl(checkoutUrl);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);

        if (checkoutUrl == null) {
            // 2xx but no checkout to send the customer to: keep the row
            // pending and let verify settle the truth.
            log.error("velora initiate: ref='{}' 2xx without checkout_url status='{}'",
                    reference, providerStatus);
            return unknownOutcomeView(deposit);
        }

        log.info("velora initiate: ref='{}' status='{}' amountGhs={}",
                reference, providerStatus, deposit.getAmountGhs());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", reference);
        view.put("checkoutUrl", checkoutUrl);
        view.put("status", "pending");
        return view;
    }

    // ─── Status poll (verifies with the provider) ─────────────────────────

    public Map<String, Object> status(User user, String reference) {
        VeloraDeposit deposit = ownedDeposit(user, reference);
        if (!deposit.isCredited()) {
            VeloraSettingsService.Resolved cfg = settingsService.resolvedOrNull();
            if (cfg != null && cfg.secretKey() != null && !cfg.secretKey().isBlank()) {
                try {
                    verifyAndReconcile(cfg, deposit);
                } catch (Exception e) {
                    // A poll must not 500 because the provider hiccuped:
                    // return the local state, the next poll reconciles.
                    log.warn("velora status: ref='{}' verify failed: {}",
                            reference, e.getMessage());
                }
            }
        }
        return statusView(deposit);
    }

    // ─── Background reconcile (stuck-pending safety net) ──────────────────

    /**
     * Owner order 2026-12-18: a pending deposit must never strand the
     * customer. The UI may be dismissed and a new deposit started while
     * this row is still pending, so the server keeps verifying recent
     * uncredited rows on its own — provider success credits exactly
     * once (WalletService dedupe), terminal failure is recorded, and
     * rows older than 24h stop being polled. Bounded per run.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void reconcilePendingDeposits() {
        VeloraSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) return;
        List<VeloraDeposit> rows;
        try {
            rows = deposits.findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
                    List.of("pending", "failed"),
                    Instant.now().minus(Duration.ofHours(24)),
                    PageRequest.of(0, 50));
        } catch (Exception e) {
            log.warn("velora reconcile: queue read failed: {}", e.getMessage());
            return;
        }
        for (VeloraDeposit deposit : rows) {
            try {
                verifyAndReconcile(cfg, deposit);
            } catch (Exception e) {
                log.warn("velora reconcile: ref='{}' verify failed: {}",
                        deposit.getReference(), e.getMessage());
            }
        }
        if (!rows.isEmpty()) {
            log.info("velora reconcile: checked {} uncredited deposit(s)", rows.size());
        }
    }

    // ─── Callback (signature already verified by the controller) ──────────

    /**
     * Handle a signature-verified callback. The body only identifies the
     * reference — credit requires an API verify confirming success with
     * matching amount/currency. Returns normally for every
     * handled/ignored outcome (the controller answers 200); throws only
     * when verify itself could not be completed, so Velora retries.
     */
    public void handleCallback(Map<String, Object> event) {
        String reference = callbackReference(event);
        if (reference == null) {
            log.warn("velora callback: no reference in body — ignored");
            return;
        }
        VeloraDeposit deposit = deposits.findById(reference).orElse(null);
        if (deposit == null) {
            // Foreign/unknown payment: acknowledge so Velora stops
            // retrying an event we can never settle.
            log.warn("velora callback: unknown reference='{}' — ignored", reference);
            return;
        }
        if (deposit.isCredited()) {
            log.info("velora callback: ref='{}' already credited — ignored", reference);
            return;
        }
        VeloraSettingsService.Resolved cfg = settingsService.resolvedOrNull();
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new IllegalStateException("Velora secret not configured — callback cannot be verified.");
        }
        log.info("velora callback: ref='{}' event='{}' — verifying with provider",
                reference, str(event.get("event")));
        verifyAndReconcile(cfg, deposit);
    }

    // ─── Verify / credit ──────────────────────────────────────────────────

    /**
     * GET /payments/verify/&lt;reference&gt;/ and apply the result.
     * Throws ApiException only when verify could not be completed
     * (timeout/unreachable/5xx) so callers can choose retry vs local
     * state; a definitive provider answer never throws.
     */
    private void verifyAndReconcile(VeloraSettingsService.Resolved cfg, VeloraDeposit deposit) {
        ProviderResponse resp;
        try {
            resp = callProvider(cfg, "GET",
                    "/payments/verify/" + URLEncoder.encode(deposit.getReference(), StandardCharsets.UTF_8) + "/",
                    null, VERIFY_TIMEOUT);
        } catch (ProviderTimeoutException e) {
            throw new ApiException("Velora verify timed out — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "VELORA_UNAVAILABLE");
        }
        if (resp.status() == 404) {
            // Provider has no record (yet) — e.g. an initialize that
            // never landed. Keep the local state; never credit.
            log.warn("velora verify: ref='{}' not found provider-side — keeping local status='{}'",
                    deposit.getReference(), deposit.getStatus());
            return;
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            log.warn("velora verify: ref='{}' provider status={}",
                    deposit.getReference(), resp.status());
            throw providerApiException(resp.status(), providerErrorMessage(resp.body()));
        }

        Map<String, Object> payment = unwrap(resp.body());
        String providerStatus = str(payment.get("status"));
        if (providerStatus == null) {
            log.warn("velora verify: ref='{}' response has no status — keeping local state",
                    deposit.getReference());
            return;
        }
        String previousStatus = deposit.getStatus();
        deposit.setProviderStatus(providerStatus);
        String mapped = VeloraSupport.mapStatus(providerStatus);
        if (!mapped.equals(previousStatus)) {
            log.info("velora verify: ref='{}' status {} -> {} (provider='{}')",
                    deposit.getReference(), previousStatus, mapped, providerStatus);
        }

        switch (mapped) {
            case "success" -> creditIfMatches(deposit, payment);
            case "failed" -> {
                if (!deposit.isCredited()) {
                    deposit.setStatus("failed");
                    deposit.setFailureCode("payment_failed");
                    deposit.setFailureMessage(firstNonBlank(
                            providerErrorMessage(payment),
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
     * verified reference/amount/currency against the record. A mismatch
     * never credits. Works from any prior state (incl. failed — late
     * confirmation).
     */
    private void creditIfMatches(VeloraDeposit deposit, Map<String, Object> payment) {
        if (deposit.isCredited()) {
            deposit.setStatus("success");
            return;
        }
        String ref = str(payment.get("reference"));
        if (ref != null && !ref.equals(deposit.getReference())) {
            log.error("velora credit refused: reference mismatch deposit='{}' provider='{}'",
                    deposit.getReference(), ref);
            return;
        }
        String currency = str(payment.get("currency"));
        // GHS-only rail: a missing currency field is tolerated when the
        // reference + exact amount match; an explicit non-GHS currency
        // is still refused.
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) {
            log.error("velora credit refused: currency='{}' ref='{}'",
                    currency, deposit.getReference());
            deposit.setStatus("failed");
            deposit.setFailureCode("currency_mismatch");
            deposit.setFailureMessage("Provider currency did not match the deposit — manual review required.");
            return;
        }
        Object providerAmount = payment.get("amount") != null ? payment.get("amount")
                : payment.get("gross_amount") != null ? payment.get("gross_amount")
                : payment.get("amount_paid");
        if (!VeloraSupport.amountMatches(providerAmount, deposit.getAmountGhs())) {
            log.error("velora credit refused: amount mismatch ref='{}' recorded={} provider='{}'",
                    deposit.getReference(), deposit.getAmountGhs(), providerAmount);
            deposit.setStatus("failed");
            deposit.setFailureCode("amount_mismatch");
            deposit.setFailureMessage("Provider amount did not match the deposit — manual review required.");
            return;
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("provider", "velora");
        metadata.put("reference", deposit.getReference());
        metadata.put("currency", "GHS");
        metadata.put("phone", deposit.getPhone() == null ? "" : deposit.getPhone());

        try {
            walletService.credit(deposit.getUserId(), deposit.getAmountGhs(),
                    TxKind.DEPOSIT, deposit.getReference(), metadata);
            log.info("velora credit: GHS {} credited userId='{}' ref='{}'",
                    deposit.getAmountGhs(), deposit.getUserId(), deposit.getReference());
        } catch (ApiException ex) {
            if (ex.getStatus().value() != 409) throw ex;
            // Already credited by a racing callback/poll — exactly-once held.
            log.warn("velora credit: ref='{}' already processed — skipping", deposit.getReference());
        }
        deposit.setCredited(true);
        deposit.setStatus("success");
        deposit.setProviderStatus("success");
        deposit.setFailureCode(null);
        deposit.setFailureMessage(null);

        // Referral commission, same as the other Ghana MoMo deposit
        // paths: idempotent per reference, failures never roll back the
        // credit.
        try {
            referralService.attributeCommission(
                    deposit.getUserId(), deposit.getAmountGhs(), deposit.getReference());
        } catch (Exception attributionEx) {
            log.error("velora credit: commission attribution failed ref='{}' — investigate",
                    deposit.getReference(), attributionEx);
        }
    }

    // ─── Provider HTTP ────────────────────────────────────────────────────

    private record ProviderResponse(int status, Map<String, Object> body) {
    }

    /** The request may have reached Velora; the outcome is unknown. */
    private static final class ProviderTimeoutException extends RuntimeException {
    }

    private ProviderResponse callProvider(VeloraSettingsService.Resolved cfg, String method,
                                          String path, Map<String, Object> body,
                                          Duration timeout) {
        // Never send an empty/missing Authorization header: Velora would
        // answer "Authentication credentials were not provided" and the
        // real cause (no secret configured) would be hidden.
        if (cfg == null || cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw new ApiException(
                    "Velora secret is not set — save it in the super admin Gateways panel.",
                    HttpStatus.BAD_GATEWAY, "VELORA_NOT_CONFIGURED");
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    // NEVER: a redirect follow can drop Authorization.
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.baseUrl() + path))
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .header("Accept", "application/json");
            if ("POST".equals(method)) {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(body == null ? Map.of() : body),
                                StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }
            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            Map<String, Object> parsed = Map.of();
            String raw = response.body();
            if (raw != null && !raw.isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = objectMapper.readValue(raw, Map.class);
                    if (m != null) parsed = m;
                } catch (Exception parseEx) {
                    log.warn("velora provider: non-JSON body status={} path='{}'",
                            response.statusCode(), path);
                }
            }
            return new ProviderResponse(response.statusCode(), parsed);
        } catch (HttpTimeoutException e) {
            log.warn("velora provider: {} {} timed out", method, path);
            throw new ProviderTimeoutException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("Velora is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "VELORA_UNAVAILABLE");
        } catch (Exception e) {
            log.warn("velora provider: {} {} unreachable: {}", method, path, e.getMessage());
            throw new ApiException("Velora is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "VELORA_UNAVAILABLE");
        }
    }

    /** Provider HTTP status → our API error, carrying error.message/detail when present. */
    private static ApiException providerApiException(int status, String providerMessage) {
        String message = providerMessage != null ? providerMessage
                : "Velora rejected the request (HTTP " + status + ").";
        return switch (status) {
            case 400 -> ApiException.badRequest("VELORA_REJECTED", message);
            case 409 -> new ApiException(message, HttpStatus.CONFLICT, "VELORA_CONFLICT");
            case 429 -> new ApiException(
                    "Velora is limiting requests right now — please try again in a few minutes.",
                    HttpStatus.TOO_MANY_REQUESTS, "VELORA_RATE_LIMITED");
            // 401/403 mean our secret/domain config is wrong — that is a
            // server-side problem, not the customer's fault.
            case 401, 403 -> new ApiException(
                    "Velora deposits are not available right now — please use another deposit method.",
                    HttpStatus.BAD_GATEWAY, "VELORA_NOT_CONFIGURED");
            default -> new ApiException(
                    providerMessage != null ? providerMessage
                            : "Velora is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "VELORA_UNAVAILABLE");
        };
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private VeloraDeposit ownedDeposit(User user, String reference) {
        VeloraDeposit deposit = reference == null ? null
                : deposits.findById(reference).orElse(null);
        if (deposit == null || !deposit.getUserId().equals(user.getId())) {
            throw ApiException.notFound("Deposit not found.");
        }
        return deposit;
    }

    private void markFailed(VeloraDeposit deposit, String code, String message) {
        deposit.setStatus("failed");
        deposit.setFailureCode(code);
        deposit.setFailureMessage(message);
        deposit.setUpdatedAt(Instant.now());
        deposits.save(deposit);
    }

    private Map<String, Object> statusView(VeloraDeposit deposit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        view.put("status", deposit.getStatus());
        view.put("amount", deposit.getAmountGhs());
        view.put("credited", deposit.isCredited());
        view.put("providerStatus", deposit.getProviderStatus());
        if (deposit.getFailureCode() != null) view.put("failureCode", deposit.getFailureCode());
        if (deposit.getFailureMessage() != null) view.put("failureMessage", deposit.getFailureMessage());
        return view;
    }

    private Map<String, Object> unknownOutcomeView(VeloraDeposit deposit) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reference", deposit.getReference());
        if (deposit.getCheckoutUrl() != null) {
            view.put("checkoutUrl", deposit.getCheckoutUrl());
        }
        view.put("status", deposit.getStatus());
        view.put("amount", deposit.getAmountGhs());
        view.put("unknownOutcome", true);
        return view;
    }

    /** Payment object from a provider body, unwrapping a {data: {...}} envelope when present. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> unwrap(Map<String, Object> body) {
        if (body == null) return Map.of();
        for (String key : new String[] {"data", "payment"}) {
            Object nested = body.get(key);
            if (nested instanceof Map<?, ?> m) {
                if (m.containsKey("status") || m.containsKey("reference")
                        || m.containsKey("checkout_url") || m.containsKey("amount")) {
                    return (Map<String, Object>) m;
                }
                Object object = m.get("object");
                if (object instanceof Map<?, ?> om
                        && (om.containsKey("status") || om.containsKey("reference"))) {
                    return (Map<String, Object>) om;
                }
            }
        }
        return body;
    }

    /** Reference from a callback body: reference | data.reference | data.object.reference | payment.reference. */
    @SuppressWarnings("unchecked")
    private static String callbackReference(Map<String, Object> event) {
        if (event == null) return null;
        String ref = str(event.get("reference"));
        if (ref != null) return ref;
        for (String key : new String[]{"data", "payment"}) {
            Object nested = event.get(key);
            if (nested instanceof Map<?, ?> m) {
                ref = str(((Map<String, Object>) m).get("reference"));
                if (ref != null) return ref;
                Object object = ((Map<String, Object>) m).get("object");
                if (object instanceof Map<?, ?> om) {
                    ref = str(((Map<String, Object>) om).get("reference"));
                    if (ref != null) return ref;
                }
            }
        }
        return null;
    }

    /** error.message / error.detail (or top-level message/detail) from a Velora error body. */
    private static String providerErrorMessage(Map<String, Object> body) {
        if (body == null) return null;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) {
            String message = detailText(m.get("message"));
            if (message != null) return message;
            message = detailText(m.get("detail"));
            if (message != null) return message;
        }
        String message = detailText(body.get("message"));
        if (message != null) return message;
        return detailText(body.get("detail"));
    }

    private static String detailText(Object raw) {
        if (raw == null) return null;
        String text = raw.toString().trim();
        if (text.isBlank()) return null;
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    private static String accountName(User user) {
        String first = str(user.getFirstName());
        String last = str(user.getLastName());
        if (first != null && last != null) return first + " " + last;
        return firstNonBlank(first, last);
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

    private String buildReference(UUID userId) {
        String nonce = Long.toHexString(System.nanoTime() & 0xFFFFFFFFL);
        return REF_PREFIX + userId.toString().replace("-", "")
                + "-" + String.format("%8s", nonce).replace(' ', '0');
    }
}
