package com.speedbet.api.payment.onewallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.superadmin.OneWalletSettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HTTP client for the One Wallet API (https://www.onenwallet.com/v1).
 * Documented endpoints only — nothing here assumes an endpoint the
 * integration guide (or the dashboard fee pages) does not name:
 *
 *   GET  /v1/account                              key check
 *   POST /v1/payment_intents                      create (Idempotency-Key)
 *   GET  /v1/payment_intents/{id}                 re-query / confirm
 *   POST /v1/payment_intents/{id}/authorize       submit OTP
 *   POST /v1/verify-number                        Ghana number pre-check
 *   POST /v1/webhook_endpoints                    register webhook
 *   GET  /v1/me/deposit-fee, /v1/me/withdrawal-fee  SA fee display
 *   POST /v1/me/payouts                           payout (Idempotency-Key)
 *   GET  /v1/me/payouts/nigeria-banks             Nigeria bank list
 *   POST /v1/me/payouts/nigeria-bank/resolve      resolve Nigeria account
 *   GET  /v1/banks?country=NG                     public bank reference
 *   POST /v1/refunds/request                      refund request (no key)
 *   GET  /v1/refunds/status/{id}                  refund status
 *   GET  /.well-known/onewallet-webhook-keys.json Ed25519 public keys
 *
 * Payment links are dashboard-only (guide §16) — there is no
 * secret-key endpoint and none is invented here.
 *
 * The secret key is passed in per call from the SA-panel settings and
 * is never logged; neither are OTPs. Provider errors keep their
 * {error:{code,message}} verbatim: the code rides on the ApiException
 * and the message is shown as-is.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OneWalletClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CREATE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration KEYS_CACHE_TTL = Duration.ofMinutes(5);
    private static final String KEYS_URL =
            "https://www.onenwallet.com/.well-known/onewallet-webhook-keys.json";

    private final ObjectMapper objectMapper;

    /** kid -> SPKI PEM, refreshed from the well-known document. */
    private final Map<String, String> webhookKeys = new ConcurrentHashMap<>();
    private volatile long webhookKeysLoadedAtMs = 0L;

    /** One provider answer: HTTP status + parsed JSON body (never null). */
    public record ProviderResponse(int status, Map<String, Object> body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** The create call timed out — outcome unknown, replay with the same key. */
    public static final class ProviderTimeoutException extends RuntimeException {
        ProviderTimeoutException(String message) {
            super(message);
        }
    }

    // ─── Documented calls ─────────────────────────────────────────────────

    public ProviderResponse account(OneWalletSettingsService.Resolved cfg) {
        return call(cfg, "GET", "/account", null, null, READ_TIMEOUT, true);
    }

    public ProviderResponse createIntent(OneWalletSettingsService.Resolved cfg,
                                         Map<String, Object> body, String idempotencyKey) {
        return call(cfg, "POST", "/payment_intents", body, idempotencyKey, CREATE_TIMEOUT, true);
    }

    /** Replay a create with its stored exact JSON body + same Idempotency-Key. */
    public ProviderResponse replayCreate(OneWalletSettingsService.Resolved cfg,
                                         String exactJsonBody, String idempotencyKey) {
        return callRaw(cfg, "POST", "/payment_intents", exactJsonBody,
                idempotencyKey, CREATE_TIMEOUT, true);
    }

    public ProviderResponse getIntent(OneWalletSettingsService.Resolved cfg, String intentId) {
        return call(cfg, "GET", "/payment_intents/" + encode(intentId),
                null, null, READ_TIMEOUT, true);
    }

    public ProviderResponse authorize(OneWalletSettingsService.Resolved cfg,
                                      String intentId, String otp) {
        return call(cfg, "POST", "/payment_intents/" + encode(intentId) + "/authorize",
                Map.of("otp", otp), null, CREATE_TIMEOUT, true);
    }

    public ProviderResponse verifyNumber(OneWalletSettingsService.Resolved cfg,
                                         Map<String, Object> body) {
        return call(cfg, "POST", "/verify-number", body, null, READ_TIMEOUT, true);
    }

    public ProviderResponse registerWebhook(OneWalletSettingsService.Resolved cfg,
                                            String url) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url);
        body.put("events", List.of("*"));
        return call(cfg, "POST", "/webhook_endpoints", body, null, READ_TIMEOUT, true);
    }

    public ProviderResponse depositFee(OneWalletSettingsService.Resolved cfg) {
        return call(cfg, "GET", "/me/deposit-fee", null, null, READ_TIMEOUT, true);
    }

    public ProviderResponse withdrawalFee(OneWalletSettingsService.Resolved cfg) {
        return call(cfg, "GET", "/me/withdrawal-fee", null, null, READ_TIMEOUT, true);
    }

    public ProviderResponse createPayout(OneWalletSettingsService.Resolved cfg,
                                         Map<String, Object> body, String idempotencyKey) {
        return call(cfg, "POST", "/me/payouts", body, idempotencyKey, CREATE_TIMEOUT, true);
    }

    public ProviderResponse nigeriaBanks(OneWalletSettingsService.Resolved cfg) {
        return call(cfg, "GET", "/me/payouts/nigeria-banks", null, null, READ_TIMEOUT, true);
    }

    public ProviderResponse resolveNigeriaBank(OneWalletSettingsService.Resolved cfg,
                                               String bankCode, String accountNumber) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bank_code", bankCode);
        body.put("account_number", accountNumber);
        return call(cfg, "POST", "/me/payouts/nigeria-bank/resolve",
                body, null, READ_TIMEOUT, true);
    }

    /** Public bank reference list (no key needed; sent anyway when configured). */
    public ProviderResponse banks(OneWalletSettingsService.Resolved cfg, String country) {
        return call(cfg, "GET", "/banks?country=" + encode(country),
                null, null, READ_TIMEOUT, cfg != null && cfg.configured());
    }

    /** Refund request is customer-facing and takes NO API key (guide §14). */
    public ProviderResponse requestRefund(OneWalletSettingsService.Resolved cfg,
                                          Map<String, Object> body) {
        return call(cfg, "POST", "/refunds/request", body, null, READ_TIMEOUT, false);
    }

    public ProviderResponse refundStatus(OneWalletSettingsService.Resolved cfg, String refundId) {
        return call(cfg, "GET", "/refunds/status/" + encode(refundId),
                null, null, READ_TIMEOUT, false);
    }

    // ─── Webhook public keys ──────────────────────────────────────────────

    /**
     * Published Ed25519 public key PEM for a kid, or null. Cached for
     * 5 minutes (the document's own cache header); an unknown kid
     * forces one refetch (key rotation) before giving up.
     */
    public String webhookPublicKey(String kid) {
        if (kid == null) return null;
        long age = System.currentTimeMillis() - webhookKeysLoadedAtMs;
        if (webhookKeys.isEmpty() || age > KEYS_CACHE_TTL.toMillis()) {
            loadWebhookKeys();
        }
        String pem = webhookKeys.get(kid);
        if (pem == null) {
            loadWebhookKeys();
            pem = webhookKeys.get(kid);
        }
        return pem;
    }

    @SuppressWarnings("unchecked")
    private synchronized void loadWebhookKeys() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT).build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(KEYS_URL))
                    .timeout(READ_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> response =
                    client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("onewallet webhook keys: HTTP {}", response.statusCode());
                return;
            }
            Map<String, Object> doc = objectMapper.readValue(response.body(), Map.class);
            Object keys = doc == null ? null : doc.get("keys");
            if (keys instanceof List<?> list) {
                Map<String, String> fresh = new ConcurrentHashMap<>();
                for (Object entry : list) {
                    if (entry instanceof Map<?, ?> key) {
                        Object kid = key.get("kid");
                        Object pem = key.get("public_key");
                        if (kid != null && pem != null) {
                            fresh.put(kid.toString(), pem.toString());
                        }
                    }
                }
                if (!fresh.isEmpty()) {
                    webhookKeys.clear();
                    webhookKeys.putAll(fresh);
                    webhookKeysLoadedAtMs = System.currentTimeMillis();
                }
            }
        } catch (Exception e) {
            log.warn("onewallet webhook keys: load failed: {}", e.getMessage());
        }
    }

    // ─── Provider error passthrough ───────────────────────────────────────

    /**
     * Turn a provider error body into an ApiException carrying the
     * provider code and message VERBATIM. Provider 401/403 (key or
     * account state) maps to 502 so a bad gateway key never reads as
     * the customer's own session expiring; other statuses pass through.
     */
    public static ApiException providerException(ProviderResponse resp) {
        String code = null;
        String message = null;
        Object error = resp.body() == null ? null : resp.body().get("error");
        if (error instanceof Map<?, ?> errorMap) {
            if (errorMap.get("code") != null) code = errorMap.get("code").toString();
            if (errorMap.get("message") != null) message = errorMap.get("message").toString();
        }
        if (message == null || message.isBlank()) {
            message = "One Wallet rejected the request (HTTP " + resp.status() + ").";
        }
        int status = resp.status();
        HttpStatus mapped = switch (status) {
            case 400 -> HttpStatus.BAD_REQUEST;
            case 402 -> HttpStatus.PAYMENT_REQUIRED;
            case 404 -> HttpStatus.NOT_FOUND;
            case 409 -> HttpStatus.CONFLICT;
            case 429 -> HttpStatus.TOO_MANY_REQUESTS;
            case 503 -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return new ApiException(message, mapped, code);
    }

    // ─── Transport ────────────────────────────────────────────────────────

    private ProviderResponse call(OneWalletSettingsService.Resolved cfg, String method,
                                  String path, Map<String, Object> body,
                                  String idempotencyKey, Duration timeout, boolean withKey) {
        String json = null;
        if (body != null) {
            try {
                json = objectMapper.writeValueAsString(body);
            } catch (Exception e) {
                throw ApiException.internal("Could not build the One Wallet request.");
            }
        }
        return callRaw(cfg, method, path, json, idempotencyKey, timeout, withKey);
    }

    private ProviderResponse callRaw(OneWalletSettingsService.Resolved cfg, String method,
                                     String path, String jsonBody,
                                     String idempotencyKey, Duration timeout, boolean withKey) {
        String baseUrl = cfg != null && cfg.baseUrl() != null
                ? cfg.baseUrl() : OneWalletSettingsService.DEFAULT_BASE_URL;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (withKey && cfg != null && cfg.configured()) {
            builder.header("Authorization", "Bearer " + cfg.secretKey());
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(
                    jsonBody == null ? "{}" : jsonBody, StandardCharsets.UTF_8));
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT).build();
            HttpResponse<String> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            Map<String, Object> parsed = parseBody(response.body());
            if (!parsed.containsKey("__status")) {
                log.info("onewallet {} {} -> HTTP {}", method, path, response.statusCode());
            }
            return new ProviderResponse(response.statusCode(), parsed);
        } catch (HttpTimeoutException e) {
            throw new ProviderTimeoutException(
                    "One Wallet did not answer in time — the outcome is unknown.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("One Wallet is unreachable right now — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "ONEWALLET_UNREACHABLE");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("onewallet {} {} unreachable: {}", method, path, e.getMessage());
            throw new ApiException("One Wallet is unreachable right now — please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "ONEWALLET_UNREACHABLE");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseBody(String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        try {
            Map<String, Object> parsed = objectMapper.readValue(raw, Map.class);
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("raw", raw.length() > 500 ? raw.substring(0, 500) : raw);
            return fallback;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
