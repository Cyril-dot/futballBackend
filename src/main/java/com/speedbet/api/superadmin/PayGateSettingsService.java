package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads and writes the PayGate settings singleton. Every read resolves
 * stored-value-else-env, so behaviour never changes until a super admin
 * deliberately saves a value in the panel. The secret key and the
 * webhook secret are stored AES-256-GCM encrypted and are never
 * returned in full — only their masks. The API base URL is not stored;
 * it stays on its env default (PAYGATE_BASE_URL — the documented host
 * is a placeholder domain, so the real one may move).
 *
 * The webhook URL this backend listens on comes from BACKEND_PUBLIC_URL
 * (app.platform.backend-public-url) plus a random per-deployment token
 * query param, generated once and stored encrypted with the settings.
 * PayGate's webhook payload and signature scheme are undocumented, so
 * the token in the registered URL is what proves a webhook call really
 * came from PayGate until a live payment proves the real shape. The
 * masked view returns the full URL so the panel can show a copyable
 * line — that exact URL is what gets registered in the PayGate
 * dashboard.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayGateSettingsService {

    public static final String DEFAULT_BASE_URL = "https://n9wg2uzquj.zite.so/api/v1";
    /** Fallback only — the live value comes from BACKEND_PUBLIC_URL. */
    public static final String DEFAULT_WEBHOOK_BASE =
            "https://futballbackend-903j.onrender.com/api/webhooks/paygate";

    private static final Duration TEST_CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final PayGateSettingsRepository settings;
    private final WebClient.Builder webClientBuilder;

    /** Env fallbacks — the same defaults as application.properties (app.paygate). */
    @Value("${app.paygate.secret-key:}")
    private String envSecretKey;

    @Value("${app.paygate.webhook-secret:}")
    private String envWebhookSecret;

    @Value("${app.paygate.base-url:https://n9wg2uzquj.zite.so/api/v1}")
    private String envBaseUrl;

    @Value("${app.platform.backend-public-url:}")
    private String backendPublicUrl;

    @Value("${app.platform.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /**
     * The webhook URL to register in the PayGate dashboard, token
     * included. Reading it generates and stores the token on first use.
     * If the stored token cannot be decrypted (JWT secret changed), the
     * URL comes back without a token and the webhook endpoint rejects
     * every call — fail closed, and the panel shows the broken URL
     * plainly instead of pretending.
     */
    @Transactional
    public String webhookUrl() {
        String base = backendPublicUrl == null ? "" : backendPublicUrl.trim();
        String url;
        if (base.isBlank()) {
            url = DEFAULT_WEBHOOK_BASE;
        } else {
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            url = base + "/api/webhooks/paygate";
        }
        String token = ensureWebhookToken();
        return token == null ? url : url + "?token=" + token;
    }

    /**
     * The stored webhook token, generating and persisting one on first
     * use. Returns null (fail closed) when the stored token cannot be
     * decrypted or a new one cannot be encrypted — never throws, so a
     * settings read can never 500 over the token.
     */
    @Transactional
    public String ensureWebhookToken() {
        try {
            PayGateSettings row = settings.findById(PayGateSettings.SINGLETON_ID).orElse(null);
            if (row != null && row.getWebhookTokenEncrypted() != null
                    && !row.getWebhookTokenEncrypted().isBlank()) {
                return PayGateSettingsCrypto.decrypt(jwtSecret, row.getWebhookTokenEncrypted());
            }
            if (!PayGateSettingsCrypto.keyUsable(jwtSecret)) {
                log.warn("paygate webhook token: no usable JWT secret — cannot generate/store the token");
                return null;
            }
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            String token = HexFormat.of().formatHex(raw);
            if (row == null) {
                row = PayGateSettings.builder().id(PayGateSettings.SINGLETON_ID).build();
            }
            row.setWebhookTokenEncrypted(PayGateSettingsCrypto.encrypt(jwtSecret, token));
            settings.save(row);
            log.info("paygate webhook token: generated and stored (register the panel webhook URL in PayGate)");
            return token;
        } catch (Exception e) {
            log.error("paygate webhook token: could not resolve the stored token — webhooks will be rejected", e);
            return null;
        }
    }

    /**
     * Constant-time check of a webhook call's token against the stored
     * one. NEVER throws: any resolution failure reads as no match
     * (fail closed — an unverifiable webhook never credits).
     */
    public boolean webhookTokenMatches(String presented) {
        if (presented == null || presented.isBlank()) return false;
        try {
            PayGateSettings row = settings.findById(PayGateSettings.SINGLETON_ID).orElse(null);
            if (row == null || row.getWebhookTokenEncrypted() == null
                    || row.getWebhookTokenEncrypted().isBlank()) {
                return false;
            }
            String stored = PayGateSettingsCrypto.decrypt(jwtSecret, row.getWebhookTokenEncrypted());
            if (stored == null || stored.isBlank()) return false;
            return MessageDigest.isEqual(
                    stored.getBytes(StandardCharsets.UTF_8),
                    presented.trim().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("paygate webhook token: comparison failed — rejecting the call: {}", e.getMessage());
            return false;
        }
    }

    /** One resolved snapshot: both secrets plus where each came from. */
    public record Resolved(
            String secretKey,
            String secretKeySource,
            String webhookSecret,
            String webhookSecretSource,
            String baseUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /**
     * One mapped provider failure: its own code, the plain reason for
     * the super admin, and the neutral wording a player may see (no
     * gateway name, nothing about keys or approval state).
     */
    public record PayGateFailure(String code, String adminMessage, String playerMessage) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        PayGateSettings row = settings.findById(PayGateSettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = PayGateSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());
        String secretKeySource = storedSecret != null ? "stored"
                : (!secretKey.isBlank() ? "env" : "none");

        String storedWebhookSecret = null;
        if (row != null && row.getWebhookSecretEncrypted() != null && !row.getWebhookSecretEncrypted().isBlank()) {
            storedWebhookSecret = PayGateSettingsCrypto.decrypt(jwtSecret, row.getWebhookSecretEncrypted());
        }
        String webhookSecret = (storedWebhookSecret != null && !storedWebhookSecret.isBlank())
                ? storedWebhookSecret
                : (envWebhookSecret == null ? "" : envWebhookSecret.trim());
        String webhookSecretSource = storedWebhookSecret != null ? "stored"
                : (!webhookSecret.isBlank() ? "env" : "none");

        String baseUrl = (envBaseUrl == null || envBaseUrl.isBlank()) ? DEFAULT_BASE_URL : envBaseUrl.trim();
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(
                secretKey, secretKeySource,
                webhookSecret, webhookSecretSource,
                baseUrl,
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /**
     * True only when a secret key resolves (stored or env). NEVER throws:
     * resolving reads the DB and may decrypt a stored secret — either can
     * fail (missing table, undecryptable secret) and a failure here must
     * never 500 a deposit or the public availability read. Any resolution
     * failure reads as "not configured" (fail closed — deposits refuse
     * without a key); the next call retries.
     */
    public boolean configured() {
        try {
            Resolved resolved = resolved();
            return resolved.secretKey() != null && !resolved.secretKey().isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Masked view for the panel — the full secrets are never returned.
     * Not read-only: reading the webhook URL generates and stores the
     * token on first use.
     */
    @Transactional
    public PayGateSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new PayGateSettingsDtos.SettingsResponse(
                !r.secretKey().isBlank(),
                PayGateSettingsCrypto.mask(r.secretKey()),
                r.secretKeySource(),
                !r.webhookSecret().isBlank(),
                PayGateSettingsCrypto.mask(r.webhookSecret()),
                r.webhookSecretSource(),
                r.baseUrl(),
                webhookUrl(),
                r.updatedAt(), r.updatedBy());
    }

    /**
     * Partial update: only non-blank fields are stored, the rest keep
     * their stored value. A blank secret keeps the existing stored
     * secret — there is no way to clear a secret from this endpoint.
     * The two secrets are independent: saving one never touches the
     * other. Throws 400 with a plain message on any validation failure.
     */
    @Transactional
    public PayGateSettingsDtos.SettingsResponse update(
            PayGateSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        PayGateSettings row = settings.findById(PayGateSettings.SINGLETON_ID)
                .orElseGet(() -> PayGateSettings.builder().id(PayGateSettings.SINGLETON_ID).build());

        if ((req.secretKey() != null && !req.secretKey().isBlank())
                || (req.webhookSecret() != null && !req.webhookSecret().isBlank())) {
            if (!PayGateSettingsCrypto.keyUsable(jwtSecret)) {
                throw ApiException.badRequest(
                        "Cannot save the PayGate key on this server — no usable JWT secret is configured. "
                                + "Set JWT_SECRET to a real secret and restart the backend, then save the key again.");
            }
        }
        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            row.setSecretKeyEncrypted(PayGateSettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (req.webhookSecret() != null && !req.webhookSecret().isBlank()) {
            row.setWebhookSecretEncrypted(PayGateSettingsCrypto.encrypt(jwtSecret, req.webhookSecret().trim()));
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }

    /**
     * Test connection. PayGate documents NO read-only endpoint (no
     * account read, no status read), so this probes with a deliberately
     * invalid create: amount 0. The outcomes map distinctly —
     * 401 the key is wrong, 403 the account is not approved, 400/422
     * the key authenticated and PayGate rejected the zero amount as
     * expected. The probe never creates a payable payment; if PayGate
     * unexpectedly accepts it (201), the response says so honestly and
     * names the payment id so nobody pays that checkout. No key
     * configured → 400.
     */
    public PayGateSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg;
        try {
            cfg = resolved();
        } catch (IllegalStateException e) {
            throw ApiException.badRequest("PAYGATE_KEY_UNREADABLE",
                    "The stored PayGate key cannot be decrypted with the current JWT secret — "
                            + "re-save the key in the super admin panel.");
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw ApiException.badRequest("PAYGATE_NOT_CONFIGURED",
                    "No PayGate secret key is set — save one in the super admin panel or set PAYGATE_SECRET_KEY.");
        }

        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("amount", BigDecimal.ZERO);
        probe.put("currency", "GHS");
        probe.put("description", "Connection test");
        probe.put("redirect_url", frontendUrl + "/deposit?method=paygate");

        Map.Entry<Integer, String> exchange;
        try {
            exchange = webClientBuilder.build()
                    .post().uri(cfg.baseUrl() + "/payments")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .header("Content-Type", "application/json")
                    .bodyValue(probe)
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(body -> Map.entry(resp.statusCode().value(), body)))
                    .timeout(TEST_CONNECTION_TIMEOUT)
                    .block();
        } catch (Exception e) {
            PayGateFailure failure = mapPayGateFailure(null, null, e);
            log.warn("paygate test-connection: unreachable code='{}' reason='{}' cause='{}'",
                    failure.code(), failure.adminMessage(), rootMessage(e));
            throw new ApiException(failure.adminMessage(), HttpStatus.BAD_GATEWAY, failure.code());
        }
        if (exchange == null) {
            throw new ApiException("PayGate returned an empty response.",
                    HttpStatus.BAD_GATEWAY, "PAYGATE_FAILED");
        }

        int status = exchange.getKey();
        String body = exchange.getValue();

        if (status == 400 || status == 422) {
            log.info("paygate test-connection: key authenticated (probe rejected with {})", status);
            return new PayGateSettingsDtos.TestConnectionResponse(true,
                    "Key authenticated — PayGate rejected the zero-amount test payment as expected, "
                            + "so the secret key and account approval are good.");
        }
        if (status >= 200 && status < 300) {
            String paymentId = extractJsonString(body, "id");
            log.warn("paygate test-connection: probe was ACCEPTED (status={} id='{}') — a payable checkout now exists",
                    status, paymentId);
            return new PayGateSettingsDtos.TestConnectionResponse(true,
                    "PayGate accepted the test probe and created payment "
                            + (paymentId != null ? paymentId : "(id not returned)")
                            + " — the key works, but do not pay that checkout; leave it to expire unpaid.");
        }

        PayGateFailure failure = mapPayGateFailure(status, body, null);
        log.warn("paygate test-connection: status={} code='{}' reason='{}' body='{}'",
                status, failure.code(), failure.adminMessage(), truncate(body, 300));
        throw new ApiException(failure.adminMessage(), HttpStatus.BAD_GATEWAY, failure.code());
    }

    /**
     * Maps a PayGate failure to its own outcome. Each failure class is
     * distinct — a rejected key (401), an unapproved account (403), an
     * unreachable host and a rate limit never collapse into one generic
     * reason. The provider's own message is kept on the rejected /
     * failed outcomes. Player wording never names the gateway or the
     * account's approval state. Pure function — see
     * PayGateFailureMappingTest.
     */
    public static PayGateFailure mapPayGateFailure(Integer status, String body, Exception error) {
        String unavailable = "This payment method is not available right now — please try another method.";
        if (status == null) {
            String chain = causeChainText(error);
            if (chain.contains("UnknownHost") || chain.contains("Connection refused")
                    || chain.contains("connect timed out") || chain.contains("timed out")
                    || chain.contains("SocketTimeout") || chain.contains("ConnectException")) {
                return new PayGateFailure("PAYGATE_UNREACHABLE",
                        "Could not reach PayGate — check the connection and PAYGATE_BASE_URL, then try again.",
                        "Could not reach the payment service — please try again in a few minutes.");
            }
            String detail = error != null ? rootMessage(error) : null;
            if (detail == null || detail.isBlank()) detail = error == null ? "no response" : error.getClass().getSimpleName();
            if (detail.length() > 200) detail = detail.substring(0, 200);
            return new PayGateFailure("PAYGATE_FAILED",
                    "PayGate could not be reached (" + detail + ").",
                    "The payment service is having trouble — please try again shortly.");
        }
        if (status == 401) {
            return new PayGateFailure("PAYGATE_AUTH_FAILED",
                    "PayGate rejected the secret key (401) — check the key saved in the super admin panel.",
                    unavailable);
        }
        if (status == 403) {
            return new PayGateFailure("PAYGATE_UNAPPROVED",
                    "PayGate refused this account (403) — the account is not approved yet, or the key has no "
                            + "access. Complete the compliance approval in the PayGate dashboard.",
                    unavailable);
        }
        if (status == 404) {
            return new PayGateFailure("PAYGATE_NOT_FOUND",
                    "PayGate has no payments endpoint at this base URL (404) — check PAYGATE_BASE_URL.",
                    unavailable);
        }
        if (status == 429) {
            return new PayGateFailure("PAYGATE_RATE_LIMITED",
                    "PayGate is limiting requests right now — try again in a few minutes.",
                    "Please wait a few minutes and try again.");
        }
        String detail = providerDetail(body);
        if (status >= 500) {
            return new PayGateFailure("PAYGATE_FAILED",
                    detail != null ? "PayGate failed (" + detail + ")." : "PayGate failed — try again shortly.",
                    "The payment service is having trouble — please try again shortly.");
        }
        return new PayGateFailure("PAYGATE_REJECTED",
                detail != null ? "PayGate rejected the request (" + detail + ")." : "PayGate rejected the request.",
                detail != null ? detail : "The payment could not be started — please try again.");
    }

    /** The provider's own error message from a JSON error body, truncated; null when none is readable. */
    private static String providerDetail(String body) {
        if (body == null || body.isBlank()) return null;
        for (String key : new String[]{"message", "detail", "error"}) {
            String value = extractJsonString(body, key);
            if (value != null && !value.isBlank()) return truncate(value, 200);
        }
        return truncate(body.trim(), 200);
    }

    /** First string value for a JSON key in a flat-ish body; null when absent or not a string. */
    static String extractJsonString(String body, String key) {
        if (body == null) return null;
        try {
            int keyIdx = body.indexOf("\"" + key + "\"");
            if (keyIdx < 0) return null;
            int colon = body.indexOf(':', keyIdx);
            if (colon < 0) return null;
            int openQuote = body.indexOf('"', colon);
            if (openQuote < 0) return null;
            // Only accept when the quote is the value itself (nothing but
            // whitespace between colon and quote) — otherwise the value is
            // an object/number and the next string belongs to another key.
            if (!body.substring(colon + 1, openQuote).isBlank()) return null;
            int closeQuote = openQuote + 1;
            while (closeQuote < body.length()) {
                char c = body.charAt(closeQuote);
                if (c == '\\') { closeQuote += 2; continue; }
                if (c == '"') break;
                closeQuote++;
            }
            if (closeQuote >= body.length()) return null;
            String value = body.substring(openQuote + 1, closeQuote);
            return value.isBlank() ? null : value;
        } catch (Exception e) {
            return null;
        }
    }

    /** The exception + cause chain as one text block, for the code scan in {@link #mapPayGateFailure}. */
    private static String causeChainText(Exception e) {
        StringBuilder out = new StringBuilder();
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null) out.append(t.getMessage()).append(" ");
            out.append(t.getClass().getName()).append(" ");
            t = t.getCause();
            if (out.length() > 4000) break;
        }
        return out.toString();
    }

    /** Deepest non-blank message in the cause chain, for logging and the catch-all outcome. */
    private static String rootMessage(Exception e) {
        String last = null;
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) last = t.getMessage();
            t = t.getCause();
        }
        return last;
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
