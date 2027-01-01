package com.speedbet.api.payment.payteller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PayTeller API client (direct MoMo, Ghana GHS only). Stateless:
 * every authenticated call takes the resolved base URL + credentials,
 * so the super-admin settings service can use it for the test
 * connection without a cycle.
 *
 *   POST /payments {amount:"50.00", currency:"GHS", reference,
 *                   customer_email, description,
 *                   checkout_mode:"direct"}
 *        -> {id, status, direct:{status_url, pay_url, sms_url}}
 *   GET  direct.status_url  -> momo_quote {principal, providerFee,
 *                              total} in pesewas, available,
 *                              paymentNetworks, moolre_code_required,
 *                              policy
 *   POST direct.pay_url {method:mtn|telecel|at, phone:0XXXXXXXXX,
 *                        fee_authorization:{policy, total:"x.xx"}}
 *        — exactly once per payment; sends the prompt to the phone
 *   POST direct.sms_url {code} — only when moolre_code_required
 *   GET  /payments/{reference}          — re-verify before credit
 *   GET  /payments/verify/{transactionId} — status poll ("success"
 *                              here vs "successful" elsewhere)
 *
 * Authenticated calls carry Authorization: Bearer &lt;apiKey&gt;,
 * X-Payteller-Merchant-ID and X-Payteller-Username. The private
 * direct URLs are payment-specific capabilities: they are asserted
 * HTTPS + provider host before every call, called server-side only,
 * and never logged or returned to the browser. Secrets are never
 * logged.
 *
 * Tight timeouts throughout. A timeout throws {@link TimeoutException}
 * — the request may have reached the provider, so the outcome is
 * unknown and the caller must settle by polling the original
 * payment, never by re-charging.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PayTellerClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CHARGE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DIRECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(10);

    private final ObjectMapper objectMapper;

    /** Provider HTTP status + parsed JSON body (empty map when unparseable). */
    public record Response(int status, Map<String, Object> body) {
    }

    /** The request may have reached the provider; the outcome is unknown. */
    public static final class TimeoutException extends RuntimeException {
    }

    /** Resolved credentials for one authenticated call. Never log this. */
    public record Credentials(String apiKey, String merchantId, String username) {
    }

    /** Create a direct payment. The reference is the provider idempotency key. */
    public Response createPayment(String baseUrl, Credentials creds, Map<String, Object> body) {
        return authenticated(baseUrl, creds, "POST", "/payments", body, CHARGE_TIMEOUT);
    }

    /** Authenticated read by our reference — the re-verify-before-credit lock. */
    public Response getPaymentByReference(String baseUrl, Credentials creds, String reference) {
        return authenticated(baseUrl, creds, "GET",
                "/payments/" + URLEncoder.encode(reference, StandardCharsets.UTF_8),
                null, VERIFY_TIMEOUT);
    }

    /** Authenticated verify by provider transaction id (status poll). */
    public Response verifyPayment(String baseUrl, Credentials creds, String transactionId) {
        return authenticated(baseUrl, creds, "GET",
                "/payments/verify/" + URLEncoder.encode(transactionId, StandardCharsets.UTF_8),
                null, VERIFY_TIMEOUT);
    }

    /**
     * Read-only credential probe for the settings test connection: a
     * GET for a reference that does not exist. 401/403 = credentials
     * rejected; any other definitive answer (404 included) = the
     * credentials were accepted. Never moves money.
     */
    public Response probe(String baseUrl, Credentials creds, String probeReference) {
        return authenticated(baseUrl, creds, "GET",
                "/payments/" + URLEncoder.encode(probeReference, StandardCharsets.UTF_8),
                null, HEALTH_TIMEOUT);
    }

    /** GET the private status URL for the momo_quote / code-required flag. */
    public Response getDirectStatus(String statusUrl) {
        return direct("GET", statusUrl, null, DIRECT_TIMEOUT);
    }

    /**
     * POST the private pay URL exactly once per payment (the caller
     * owns the once-guard). fee_authorization echoes the quote policy
     * and the total the customer approved, as a decimal string.
     */
    public Response submitDirectPayment(String payUrl, String method, String phone,
                                        Object policy, BigDecimal totalGhs) {
        Map<String, Object> feeAuthorization = new LinkedHashMap<>();
        feeAuthorization.put("policy", policy);
        feeAuthorization.put("total", PayTellerSupport.amountString(totalGhs));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("method", method);
        body.put("phone", phone == null ? "" : phone.trim());
        body.put("fee_authorization", feeAuthorization);
        return direct("POST", payUrl, body, CHARGE_TIMEOUT);
    }

    /**
     * POST the SMS verification code to the private sms URL. The code
     * is forwarded once and never stored or logged by us.
     */
    public Response submitDirectSmsCode(String smsUrl, String code) {
        return direct("POST", smsUrl,
                Map.of("code", code == null ? "" : code.trim()), DIRECT_TIMEOUT);
    }

    // ─── Transport ────────────────────────────────────────────────────────

    private Response authenticated(String baseUrl, Credentials creds, String method,
                                   String path, Map<String, Object> body, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + creds.apiKey())
                .header("X-Payteller-Merchant-ID", creds.merchantId())
                .header("X-Payteller-Username", creds.username());
        return send(builder, method, body, timeout, method + " " + path);
    }

    private Response direct(String method, String url, Map<String, Object> body,
                            Duration timeout) {
        // Assert before any call: HTTPS + provider host only. The URL
        // itself is a private capability — it never appears in logs
        // or error messages.
        String target = PayTellerSupport.assertDirectUrl(url);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(target))
                .timeout(timeout)
                .header("Accept", "application/json")
                .header("X-Payteller-Client", "web");
        return send(builder, method, body, timeout, method + " direct-url");
    }

    private Response send(HttpRequest.Builder builder, String method,
                          Map<String, Object> body, Duration timeout, String label) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .build();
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
                    log.warn("payteller provider: non-JSON body status={} call='{}'",
                            response.statusCode(), label);
                }
            }
            return new Response(response.statusCode(), parsed);
        } catch (HttpTimeoutException e) {
            log.warn("payteller provider: {} timed out", label);
            throw new TimeoutException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            // No URL / header / body in the message: direct URLs and
            // credentials are private.
            log.warn("payteller provider: {} unreachable: {}", label, e.getMessage());
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(PayTellerSupport.UNAVAILABLE_MESSAGE,
                HttpStatus.SERVICE_UNAVAILABLE, "PAYTELLER_UNAVAILABLE");
    }

    // ─── Body extraction ──────────────────────────────────────────────────

    /** The data object from a provider body, unwrapping a {data: {...}} envelope when present. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> data(Map<String, Object> body) {
        if (body == null) return Map.of();
        Object nested = body.get("data");
        if (nested instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return body;
    }

    /** True when the body carries a provider error ({error: "..."} or {error:{code,message}}). */
    public static boolean failed(Map<String, Object> body) {
        if (body == null) return false;
        Object error = body.get("error");
        if (error instanceof Map<?, ?>) return true;
        return error != null && !error.toString().isBlank();
    }

    /** Provider error code (error.code | code), or null. */
    public static String errorCode(Map<String, Object> body) {
        if (body == null) return null;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) {
            String code = text(m.get("code"));
            if (code != null) return code;
        }
        return text(body.get("code"));
    }

    /**
     * Provider error message verbatim: error (string) |
     * error.message | message. Null when the body carries none.
     * Server-side / scrubbed before it reaches the customer.
     */
    public static String errorMessage(Map<String, Object> body) {
        if (body == null) return null;
        Object error = body.get("error");
        if (error instanceof Map<?, ?> m) {
            String message = text(m.get("message"));
            if (message != null) return message;
        } else {
            String message = text(error);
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
}
