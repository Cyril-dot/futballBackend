package com.speedbet.api.superadmin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Reads and writes the AkwaPay settings singleton. Every read resolves
 * stored-value-else-env, so behaviour never changes until a super admin
 * deliberately saves a value in the panel. The secret key and the webhook
 * secret are stored AES-256-GCM encrypted and are never returned in full
 * — only their masks. The API base URL is not stored; it stays on its
 * env default (https://akwapayapi.onrender.com/v1).
 *
 * The webhook URL this backend listens on comes from BACKEND_PUBLIC_URL
 * (app.platform.backend-public-url) — it is returned in the masked view
 * so the panel can show a copyable line, and it is the URL the webhook
 * secret must be registered under in the ShinobiPay dashboard.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AkwaPaySettingsService {

    public static final String DEFAULT_BASE_URL = "https://akwapayapi.onrender.com/v1";
    /** Fallback only — the live value comes from BACKEND_PUBLIC_URL. */
    public static final String DEFAULT_WEBHOOK_URL =
            "https://futballbackend-903j.onrender.com/api/webhooks/akwapay";

    private static final Duration TEST_CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final AkwaPaySettingsRepository settings;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper objectMapper;

    /** Env fallbacks — the same defaults as application.properties (app.akwapay). */
    @Value("${app.akwapay.secret-key:}")
    private String envSecretKey;

    @Value("${app.akwapay.webhook-secret:}")
    private String envWebhookSecret;

    @Value("${app.akwapay.base-url:https://akwapayapi.onrender.com/v1}")
    private String envBaseUrl;

    @Value("${app.platform.backend-public-url:}")
    private String backendPublicUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The webhook URL this backend listens on, from BACKEND_PUBLIC_URL. */
    public String webhookUrl() {
        String base = backendPublicUrl == null ? "" : backendPublicUrl.trim();
        if (base.isBlank()) return DEFAULT_WEBHOOK_URL;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/api/webhooks/akwapay";
    }

    /** One resolved snapshot: both secrets plus where each came from. */
    public record Resolved(
            String secretKey,
            String secretKeySource,
            String webhookSecret,
            String webhookSecretSource,
            String baseUrl,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** One mapped provider failure: its own code and its own reason. */
    public record AccountFailure(String code, String message) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        AkwaPaySettings row = settings.findById(AkwaPaySettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = AkwaPaySettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());
        String secretKeySource = storedSecret != null ? "stored"
                : (!secretKey.isBlank() ? "env" : "none");

        String storedWebhookSecret = null;
        if (row != null && row.getWebhookSecretEncrypted() != null && !row.getWebhookSecretEncrypted().isBlank()) {
            storedWebhookSecret = AkwaPaySettingsCrypto.decrypt(jwtSecret, row.getWebhookSecretEncrypted());
        }
        String webhookSecret = (storedWebhookSecret != null && !storedWebhookSecret.isBlank())
                ? storedWebhookSecret
                : (envWebhookSecret == null ? "" : envWebhookSecret.trim());
        String webhookSecretSource = storedWebhookSecret != null ? "stored"
                : (!webhookSecret.isBlank() ? "env" : "none");

        String baseUrl = (envBaseUrl == null || envBaseUrl.isBlank()) ? DEFAULT_BASE_URL : envBaseUrl.trim();

        return new Resolved(
                secretKey, secretKeySource,
                webhookSecret, webhookSecretSource,
                baseUrl, webhookUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /**
     * True only when a secret key resolves (stored or env). NEVER throws:
     * resolving reads the DB and may decrypt a stored secret — either can
     * fail (missing table, undecryptable secret) and a failure here must
     * never 500 a deposit or a webhook. Any resolution failure reads as
     * "not configured" (fail closed — deposits refuse without a key);
     * the next call retries.
     */
    public boolean configured() {
        try {
            Resolved resolved = resolved();
            return resolved.secretKey() != null && !resolved.secretKey().isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /** Masked view for the panel — the full secrets are never returned. */
    @Transactional(readOnly = true)
    public AkwaPaySettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new AkwaPaySettingsDtos.SettingsResponse(
                !r.secretKey().isBlank(),
                AkwaPaySettingsCrypto.mask(r.secretKey()),
                r.secretKeySource(),
                !r.webhookSecret().isBlank(),
                AkwaPaySettingsCrypto.mask(r.webhookSecret()),
                r.webhookSecretSource(),
                r.baseUrl(),
                r.webhookUrl(),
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
    public AkwaPaySettingsDtos.SettingsResponse update(
            AkwaPaySettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        AkwaPaySettings row = settings.findById(AkwaPaySettings.SINGLETON_ID)
                .orElseGet(() -> AkwaPaySettings.builder().id(AkwaPaySettings.SINGLETON_ID).build());

        if ((req.secretKey() != null && !req.secretKey().isBlank())
                || (req.webhookSecret() != null && !req.webhookSecret().isBlank())) {
            if (!AkwaPaySettingsCrypto.keyUsable(jwtSecret)) {
                throw ApiException.badRequest(
                        "Cannot save the AkwaPay key on this server — no usable JWT secret is configured. "
                                + "Set JWT_SECRET to a real secret and restart the backend, then save the key again.");
            }
        }
        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            row.setSecretKeyEncrypted(AkwaPaySettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (req.webhookSecret() != null && !req.webhookSecret().isBlank()) {
            row.setWebhookSecretEncrypted(AkwaPaySettingsCrypto.encrypt(jwtSecret, req.webhookSecret().trim()));
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }

    /**
     * Read-only test connection: GET /v1/account on the ShinobiPay API
     * with the resolved secret key. It proves the key works against the
     * intended merchant account and reads only — it never creates a
     * payment, never sends a prompt, never moves money. On success the
     * merchant id and mode (live / test) come back. On failure the
     * provider's own reason is thrown (502, distinct code — never a
     * generic "connection failed"). No key configured → 400.
     */
    public AkwaPaySettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg;
        try {
            cfg = resolved();
        } catch (IllegalStateException e) {
            throw ApiException.badRequest("AKWAPAY_KEY_UNREADABLE",
                    "The stored ShinobiPay key cannot be decrypted with the current JWT secret — "
                            + "re-save the key in the super admin panel.");
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw ApiException.badRequest("AKWAPAY_NOT_CONFIGURED",
                    "No ShinobiPay secret key is set — save one in the super admin panel or set AKWAPAY_SECRET_KEY.");
        }

        Map.Entry<Integer, String> exchange;
        try {
            exchange = webClientBuilder.build()
                    .get().uri(cfg.baseUrl() + "/account")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(body -> Map.entry(resp.statusCode().value(), body)))
                    .timeout(TEST_CONNECTION_TIMEOUT)
                    .block();
        } catch (Exception e) {
            AccountFailure failure = mapAccountFailure(null, null, e);
            log.warn("akwapay test-connection: shinobiPay unreachable code='{}' reason='{}' cause='{}'",
                    failure.code(), failure.message(), rootMessage(e));
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }
        if (exchange == null) {
            throw new ApiException("ShinobiPay returned an empty response.",
                    HttpStatus.BAD_GATEWAY, "SHINOBIPAY_FAILED");
        }

        int status = exchange.getKey();
        String body = exchange.getValue();
        if (status < 200 || status >= 300) {
            AccountFailure failure = mapAccountFailure(status, body, null);
            log.warn("akwapay test-connection: shinobiPay status={} code='{}' reason='{}' body='{}'",
                    status, failure.code(), failure.message(), truncate(body, 300));
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }

        String merchantId = null;
        String mode = null;
        try {
            @SuppressWarnings("unchecked")
            var parsed = (Map<String, Object>) objectMapper.readValue(body, Map.class);
            if (parsed.get("merchant_id") != null) merchantId = String.valueOf(parsed.get("merchant_id"));
            if (parsed.get("mode") != null) mode = String.valueOf(parsed.get("mode"));
        } catch (Exception e) {
            log.warn("akwapay test-connection: account body was not JSON — treating as connected without merchant detail");
        }
        String detail = merchantId != null
                ? "Connected to ShinobiPay as merchant " + merchantId
                        + (mode != null ? " (" + mode + " mode)." : ".")
                : "Connected to ShinobiPay.";
        log.info("akwapay test-connection: ok merchantId='{}' mode='{}'", merchantId, mode);
        return new AkwaPaySettingsDtos.TestConnectionResponse(true, merchantId, mode, detail);
    }

    /**
     * Maps a ShinobiPay account-read failure to its own outcome. Each
     * failure class is distinct — a rejected key (401), an unreachable
     * host and a rate limit never collapse into one generic reason. The
     * provider's own message is kept on the catch-all outcome; a missing
     * reason is a defect in this mapping, not something to paper over.
     * Pure function — see AkwaPayAccountFailureMappingTest.
     */
    public static AccountFailure mapAccountFailure(Integer status, String body, Exception error) {
        if (status == null) {
            String chain = causeChainText(error);
            if (chain.contains("UnknownHost") || chain.contains("Connection refused")
                    || chain.contains("connect timed out") || chain.contains("timed out")
                    || chain.contains("SocketTimeout") || chain.contains("ConnectException")) {
                return new AccountFailure("SHINOBIPAY_UNREACHABLE",
                        "Could not reach ShinobiPay — check the connection and try again.");
            }
            String detail = error != null ? rootMessage(error) : null;
            if (detail == null || detail.isBlank()) detail = error == null ? "no response" : error.getClass().getSimpleName();
            if (detail.length() > 200) detail = detail.substring(0, 200);
            return new AccountFailure("SHINOBIPAY_FAILED", "ShinobiPay could not be reached (" + detail + ").");
        }
        if (status == 401) {
            return new AccountFailure("SHINOBIPAY_AUTH_FAILED",
                    "ShinobiPay rejected the secret key — check the key saved in the super admin panel.");
        }
        if (status == 403) {
            return new AccountFailure("SHINOBIPAY_FORBIDDEN",
                    "ShinobiPay refused this key — it may not have access to this merchant account.");
        }
        if (status == 404) {
            return new AccountFailure("SHINOBIPAY_NOT_FOUND",
                    "ShinobiPay has no account endpoint at this base URL — check the base URL.");
        }
        if (status == 429) {
            return new AccountFailure("SHINOBIPAY_RATE_LIMITED",
                    "ShinobiPay is limiting requests right now — try again in a few minutes.");
        }
        String detail = providerDetail(body);
        if (status >= 500) {
            return new AccountFailure("SHINOBIPAY_FAILED",
                    detail != null ? "ShinobiPay failed (" + detail + ")." : "ShinobiPay failed — try again shortly.");
        }
        return new AccountFailure("SHINOBIPAY_REJECTED",
                detail != null ? "ShinobiPay rejected the request (" + detail + ")." : "ShinobiPay rejected the request.");
    }

    /** The provider's own error message from a JSON error body, truncated; null when none is readable. */
    private static String providerDetail(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            String trimmed = body.trim();
            int msgIdx = trimmed.indexOf("\"message\"");
            if (msgIdx < 0) return truncate(trimmed, 200);
            int colon = trimmed.indexOf(':', msgIdx);
            int openQuote = trimmed.indexOf('"', colon);
            int closeQuote = openQuote < 0 ? -1 : trimmed.indexOf('"', openQuote + 1);
            if (openQuote < 0 || closeQuote < 0) return truncate(trimmed, 200);
            String msg = trimmed.substring(openQuote + 1, closeQuote);
            return msg.isBlank() ? null : msg;
        } catch (Exception e) {
            return truncate(body, 200);
        }
    }

    /** The exception + cause chain as one text block, for the code scan in {@link #mapAccountFailure}. */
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
