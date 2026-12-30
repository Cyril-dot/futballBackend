package com.speedbet.api.payment.kevpay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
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
import java.util.Map;

/**
 * kevPay API client (Bearer sk_ secret for merchant calls, client
 * secret ?cs= for direct-checkout calls; amounts integer pesewas,
 * GHS only). Stateless: every call takes the resolved base URL +
 * credentials, so the super-admin settings service can use it for
 * the test connection / webhook registration without a cycle.
 *
 *   POST /v1/payment_intents            {amount, currency, reference,
 *                                        customer{phone}, method,
 *                                        network} + Idempotency-Key
 *                                       -> {id, status, merchant_amount,
 *                                           client_secret, checkout_url}
 *   POST /v1/checkout/{id}/prepare?cs=  account check (never refuses)
 *   POST /v1/checkout/{id}/momo?cs=     send the MoMo prompt
 *                                       (409 already_submitted = poll)
 *   POST /v1/checkout/{id}/validate?cs= {otp} (only on submit_otp)
 *   GET  /v1/checkout/{id}?cs=          status; re-queries gateway
 *   GET  /v1/account                    {merchant_id, mode} (test)
 *   POST /v1/webhook_endpoints          {url} -> {id, secret whsec_}
 *   Errors: {error:{code, message}} — message carried verbatim.
 *
 * Tight timeouts throughout. A timeout throws {@link TimeoutException}
 * — the request may have reached kevPay, so the outcome is unknown
 * and the caller must settle by polling the original intent, never
 * by re-charging. Secrets are never logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KevPayClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CHARGE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(10);

    private final ObjectMapper objectMapper;

    /** Provider HTTP status + parsed JSON body (empty map when unparseable). */
    public record Response(int status, Map<String, Object> body) {
    }

    /** The request may have reached kevPay; the outcome is unknown. */
    public static final class TimeoutException extends RuntimeException {
    }

    public Response createIntent(String baseUrl, String secret,
                                 Map<String, Object> body, String idempotencyKey) {
        return call(baseUrl, secret, "POST", "/v1/payment_intents", body,
                CHARGE_TIMEOUT, idempotencyKey);
    }

    public Response prepare(String baseUrl, String intentId, String clientSecret,
                            Map<String, Object> body) {
        return call(baseUrl, null, "POST", checkoutPath(intentId, "/prepare", clientSecret),
                body, CHARGE_TIMEOUT, null);
    }

    public Response momo(String baseUrl, String intentId, String clientSecret,
                         Map<String, Object> body) {
        return call(baseUrl, null, "POST", checkoutPath(intentId, "/momo", clientSecret),
                body, CHARGE_TIMEOUT, null);
    }

    public Response validateOtp(String baseUrl, String intentId, String clientSecret,
                                String otp) {
        return call(baseUrl, null, "POST", checkoutPath(intentId, "/validate", clientSecret),
                Map.of("otp", otp), CHARGE_TIMEOUT, null);
    }

    public Response checkoutStatus(String baseUrl, String intentId, String clientSecret) {
        return call(baseUrl, null, "GET", checkoutPath(intentId, "", clientSecret),
                null, VERIFY_TIMEOUT, null);
    }

    /** Authenticated account read (test connection). */
    public Response account(String baseUrl, String secret) {
        return call(baseUrl, secret, "GET", "/v1/account", null, HEALTH_TIMEOUT, null);
    }

    /** Register our webhook endpoint; the whsec_ secret is returned once. */
    public Response registerWebhook(String baseUrl, String secret, String url) {
        return call(baseUrl, secret, "POST", "/v1/webhook_endpoints",
                Map.of("url", url), HEALTH_TIMEOUT, null);
    }

    private static String checkoutPath(String intentId, String suffix, String clientSecret) {
        return "/v1/checkout/"
                + URLEncoder.encode(intentId, StandardCharsets.UTF_8)
                + suffix + "?cs="
                + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
    }

    private Response call(String baseUrl, String secret, String method, String path,
                          Map<String, Object> body, Duration timeout, String idempotencyKey) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .build();
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Accept", "application/json");
            if (secret != null && !secret.isBlank()) {
                builder.header("Authorization", "Bearer " + secret);
            }
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                builder.header("Idempotency-Key", idempotencyKey);
            }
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
                    log.warn("kevpay provider: non-JSON body status={} path='{}'",
                            response.statusCode(), safePath(path));
                }
            }
            return new Response(response.statusCode(), parsed);
        } catch (HttpTimeoutException e) {
            log.warn("kevpay provider: {} {} timed out", method, safePath(path));
            throw new TimeoutException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("kevpay provider: {} {} unreachable: {}", method, safePath(path), e.getMessage());
            throw unavailable();
        }
    }

    /** Path without the ?cs= client secret — safe to log. */
    private static String safePath(String path) {
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private static ApiException unavailable() {
        return new ApiException("Deposits are unavailable right now. Please try again shortly.",
                HttpStatus.BAD_GATEWAY, "KEVPAY_UNAVAILABLE");
    }

    /** True when the body is a kevPay error envelope {error:{code,message}}. */
    public static boolean failed(Map<String, Object> body) {
        return body != null && body.get("error") instanceof Map<?, ?>;
    }

    /** The data object from a provider body, unwrapping a {data: {...}} envelope when present. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> data(Map<String, Object> body) {
        if (body == null) return Map.of();
        Object nested = body.get("data");
        if (nested instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return body;
    }

    /** Provider error code (error.code), or null. */
    public static String errorCode(Map<String, Object> body) {
        if (body == null) return null;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) return text(m.get("code"));
        return null;
    }

    /**
     * Provider error message verbatim: error.message | message.
     * Null when the body carries none.
     */
    public static String errorMessage(Map<String, Object> body) {
        if (body == null) return null;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) {
            String message = text(m.get("message"));
            if (message != null) return message;
        }
        return text(body.get("message"));
    }

    private static String text(Object raw) {
        if (raw == null) return null;
        String value = raw.toString().trim();
        if (value.isBlank()) return null;
        return value.length() > 300 ? value.substring(0, 300) : value;
    }

    /**
     * Provider HTTP status -> our API error. The provider message is
     * carried verbatim when present; only the HTTP status is mapped
     * (401/403 mean our secret config is wrong — a server-side 502,
     * not the customer's fault; the message still shows verbatim).
     */
    public static ApiException providerApiException(int status, String providerMessage) {
        String message = providerMessage != null ? providerMessage
                : "The deposit was rejected (HTTP " + status + ").";
        return switch (status) {
            case 400, 402, 410, 422 -> ApiException.badRequest("KEVPAY_REJECTED", message);
            case 409 -> new ApiException(message, HttpStatus.CONFLICT, "KEVPAY_CONFLICT");
            case 429 -> new ApiException(message, HttpStatus.TOO_MANY_REQUESTS, "KEVPAY_RATE_LIMITED");
            case 401, 403 -> new ApiException(message, HttpStatus.BAD_GATEWAY, "KEVPAY_NOT_CONFIGURED");
            default -> new ApiException(
                    providerMessage != null ? providerMessage
                            : "Deposits are unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "KEVPAY_UNAVAILABLE");
        };
    }
}
