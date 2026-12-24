package com.speedbet.api.payment.opustack;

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
 * OpusTack Pay API client (Bearer secret, amounts in integer pesewas,
 * GHS). Stateless: every call takes the resolved base URL + secret, so
 * the super-admin settings service can use it for the test connection
 * without a dependency cycle.
 *
 *   POST /v1/charge                  {email, amount, phone, network,
 *                                     currency, reference, callback_url,
 *                                     metadata}
 *                                    -> data{reference, status, next_action}
 *   POST /v1/charge/submit_otp       {reference, otp}
 *   GET  /v1/transactions/verify/:ref -> data{status, amount, fee, net,
 *                                     currency, channel}
 *   GET  /v1/balance                 -> data{...} (test connection)
 *
 * Tight timeouts throughout. A timeout throws {@link TimeoutException}
 * — the request may have reached OpusTack, so the outcome is unknown
 * and the caller must settle by verifying the original reference,
 * never by re-charging. The secret and OTPs are never logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpusTackClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CHARGE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration OTP_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration BALANCE_TIMEOUT = Duration.ofSeconds(10);

    private final ObjectMapper objectMapper;

    /** Provider HTTP status + parsed JSON body (empty map when unparseable). */
    public record Response(int status, Map<String, Object> body) {
    }

    /** The request may have reached OpusTack; the outcome is unknown. */
    public static final class TimeoutException extends RuntimeException {
    }

    public Response charge(String baseUrl, String secret, Map<String, Object> body) {
        return call(baseUrl, secret, "POST", "/v1/charge", body, CHARGE_TIMEOUT);
    }

    public Response submitOtp(String baseUrl, String secret, String reference, String otp) {
        return call(baseUrl, secret, "POST", "/v1/charge/submit_otp",
                Map.of("reference", reference, "otp", otp), OTP_TIMEOUT);
    }

    public Response verify(String baseUrl, String secret, String reference) {
        return call(baseUrl, secret, "GET",
                "/v1/transactions/verify/"
                        + URLEncoder.encode(reference, StandardCharsets.UTF_8),
                null, VERIFY_TIMEOUT);
    }

    public Response balance(String baseUrl, String secret) {
        return call(baseUrl, secret, "GET", "/v1/balance", null, BALANCE_TIMEOUT);
    }

    private Response call(String baseUrl, String secret, String method, String path,
                          Map<String, Object> body, Duration timeout) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .build();
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + secret)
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
                    log.warn("opustack provider: non-JSON body status={} path='{}'",
                            response.statusCode(), path);
                }
            }
            return new Response(response.statusCode(), parsed);
        } catch (HttpTimeoutException e) {
            log.warn("opustack provider: {} {} timed out", method, path);
            throw new TimeoutException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("opustack provider: {} {} unreachable: {}", method, path, e.getMessage());
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException("OpusTack Pay is unavailable right now. Please try again shortly.",
                HttpStatus.BAD_GATEWAY, "OPUSTACK_UNAVAILABLE");
    }

    /** The data object from a provider body, unwrapping a {data: {...}} envelope when present. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> data(Map<String, Object> body) {
        if (body == null) return Map.of();
        Object nested = body.get("data");
        if (nested instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return body;
    }

    /**
     * Provider error message verbatim: message | error.message |
     * error.detail | detail. Null when the body carries none.
     */
    public static String errorMessage(Map<String, Object> body) {
        if (body == null) return null;
        String message = text(body.get("message"));
        if (message != null) return message;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) {
            message = text(m.get("message"));
            if (message != null) return message;
            message = text(m.get("detail"));
            if (message != null) return message;
        } else {
            message = text(error);
            if (message != null) return message;
        }
        return text(body.get("detail"));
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
     * not the customer's fault).
     */
    public static ApiException providerApiException(int status, String providerMessage) {
        String message = providerMessage != null ? providerMessage
                : "OpusTack Pay rejected the request (HTTP " + status + ").";
        return switch (status) {
            case 400, 422 -> ApiException.badRequest("OPUSTACK_REJECTED", message);
            case 409 -> new ApiException(message, HttpStatus.CONFLICT, "OPUSTACK_CONFLICT");
            case 429 -> new ApiException(message, HttpStatus.TOO_MANY_REQUESTS, "OPUSTACK_RATE_LIMITED");
            case 401, 403 -> new ApiException(message, HttpStatus.BAD_GATEWAY, "OPUSTACK_NOT_CONFIGURED");
            default -> new ApiException(
                    providerMessage != null ? providerMessage
                            : "OpusTack Pay is unavailable right now. Please try again shortly.",
                    HttpStatus.BAD_GATEWAY, "OPUSTACK_UNAVAILABLE");
        };
    }
}
