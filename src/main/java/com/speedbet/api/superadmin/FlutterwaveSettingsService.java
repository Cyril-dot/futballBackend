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
import java.util.List;
import java.util.Map;

/**
 * Reads and writes the Flutterwave settings singleton. Every read resolves
 * stored-value-else-env, so behaviour never changes until a super admin
 * deliberately saves a value in the panel. The v3 secret key and the
 * webhook secret hash are stored AES-256-GCM encrypted and are never
 * returned in full — only their masks. The API base URL is not stored;
 * it stays on its env default (https://api.flutterwave.com/v3).
 *
 * The webhook URL this backend listens on comes from BACKEND_PUBLIC_URL
 * (app.platform.backend-public-url) — it is returned in the masked view
 * so the panel can show a copyable line, and it is the URL the webhook
 * secret hash must be registered under in the Flutterwave dashboard
 * (Settings > Webhooks). Flutterwave supports only ONE webhook URL per
 * account, and the router at that URL already handles every NGN event.
 *
 * Hot-path accessors ({@link #resolvedSecretKey()} /
 * {@link #resolvedWebhookHash()}) NEVER throw: resolving reads the DB and
 * may decrypt a stored secret — either can fail (missing table,
 * undecryptable secret) and a failure there must never 500 a deposit, a
 * withdrawal or a webhook. Any resolution failure reads as "no stored
 * value" and the caller falls back to its env value; a wrong key can only
 * fail authentication at Flutterwave, it can never move money wrongly.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FlutterwaveSettingsService {

    public static final String DEFAULT_BASE_URL = "https://api.flutterwave.com/v3";
    /** Fallback only — the live value comes from BACKEND_PUBLIC_URL. */
    public static final String DEFAULT_WEBHOOK_URL =
            "https://futballbackend-903j.onrender.com/api/webhooks/flutterwave";

    private static final Duration TEST_CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final FlutterwaveSettingsRepository settings;
    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper objectMapper;

    /** Env fallbacks — the same defaults as application.properties (app.flutterwave). */
    @Value("${app.flutterwave.secret-key:}")
    private String envSecretKey;

    @Value("${app.flutterwave.webhook-hash:}")
    private String envWebhookHash;

    @Value("${app.flutterwave.base-url:https://api.flutterwave.com/v3}")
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
        return base + "/api/webhooks/flutterwave";
    }

    /** One resolved snapshot: both secrets plus where each came from. */
    public record Resolved(
            String secretKey,
            String secretKeySource,
            String webhookHash,
            String webhookHashSource,
            String baseUrl,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** One mapped provider failure: its own code and its own reason. */
    public record ProviderFailure(String code, String message) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        FlutterwaveSettings row = settings.findById(FlutterwaveSettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = FlutterwaveSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());
        String secretKeySource = storedSecret != null ? "stored"
                : (!secretKey.isBlank() ? "env" : "none");

        String storedWebhookHash = null;
        if (row != null && row.getWebhookHashEncrypted() != null && !row.getWebhookHashEncrypted().isBlank()) {
            storedWebhookHash = FlutterwaveSettingsCrypto.decrypt(jwtSecret, row.getWebhookHashEncrypted());
        }
        String webhookHash = (storedWebhookHash != null && !storedWebhookHash.isBlank())
                ? storedWebhookHash
                : (envWebhookHash == null ? "" : envWebhookHash.trim());
        String webhookHashSource = storedWebhookHash != null ? "stored"
                : (!webhookHash.isBlank() ? "env" : "none");

        String baseUrl = (envBaseUrl == null || envBaseUrl.isBlank()) ? DEFAULT_BASE_URL : envBaseUrl.trim();

        return new Resolved(
                secretKey, secretKeySource,
                webhookHash, webhookHashSource,
                baseUrl, webhookUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /**
     * The resolved v3 secret key, or "" when none resolves or resolution
     * itself fails. NEVER throws — see the class doc. Callers fall back to
     * their env value when this is blank.
     */
    public String resolvedSecretKey() {
        try {
            String key = resolved().secretKey();
            return key == null ? "" : key;
        } catch (Exception e) {
            log.warn("flutterwave settings: stored secret key unreadable — falling back to env: {}", e.getMessage());
            return "";
        }
    }

    /**
     * The resolved webhook secret hash, or "" when none resolves or
     * resolution itself fails. NEVER throws — see the class doc.
     */
    public String resolvedWebhookHash() {
        try {
            String hash = resolved().webhookHash();
            return hash == null ? "" : hash;
        } catch (Exception e) {
            log.warn("flutterwave settings: stored webhook hash unreadable — falling back to env: {}", e.getMessage());
            return "";
        }
    }

    /**
     * True only when a secret key resolves (stored or env). NEVER throws:
     * a resolution failure reads as "not configured" (fail closed —
     * deposits and withdrawals refuse without a key); the next call
     * retries.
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
    public FlutterwaveSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new FlutterwaveSettingsDtos.SettingsResponse(
                !r.secretKey().isBlank(),
                FlutterwaveSettingsCrypto.mask(r.secretKey()),
                r.secretKeySource(),
                !r.webhookHash().isBlank(),
                FlutterwaveSettingsCrypto.mask(r.webhookHash()),
                r.webhookHashSource(),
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
    public FlutterwaveSettingsDtos.SettingsResponse update(
            FlutterwaveSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        FlutterwaveSettings row = settings.findById(FlutterwaveSettings.SINGLETON_ID)
                .orElseGet(() -> FlutterwaveSettings.builder().id(FlutterwaveSettings.SINGLETON_ID).build());

        if ((req.secretKey() != null && !req.secretKey().isBlank())
                || (req.webhookHash() != null && !req.webhookHash().isBlank())) {
            if (!FlutterwaveSettingsCrypto.keyUsable(jwtSecret)) {
                throw ApiException.badRequest(
                        "Cannot save the Flutterwave key on this server — no usable JWT secret is configured. "
                                + "Set JWT_SECRET to a real secret and restart the backend, then save the key again.");
            }
        }
        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            row.setSecretKeyEncrypted(FlutterwaveSettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (req.webhookHash() != null && !req.webhookHash().isBlank()) {
            row.setWebhookHashEncrypted(FlutterwaveSettingsCrypto.encrypt(jwtSecret, req.webhookHash().trim()));
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }

    /**
     * Read-only test connection: GET /v3/banks/NG on the Flutterwave API
     * with the resolved secret key. It proves the key works and reads
     * only — it never creates a payment, never sends a transfer, never
     * moves money. On success the number of Nigerian banks listed comes
     * back as the proof detail. On failure the provider's own reason is
     * thrown (502, distinct code — never a generic "connection failed").
     * No key configured → 400.
     */
    public FlutterwaveSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg;
        try {
            cfg = resolved();
        } catch (IllegalStateException e) {
            throw ApiException.badRequest("FLUTTERWAVE_KEY_UNREADABLE",
                    "The stored Flutterwave key cannot be decrypted with the current JWT secret — "
                            + "re-save the key in the super admin panel.");
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            throw ApiException.badRequest("FLUTTERWAVE_NOT_CONFIGURED",
                    "No Flutterwave secret key is set — save one in the super admin panel or set FLUTTERWAVE_SECRET_KEY.");
        }

        Map.Entry<Integer, String> exchange;
        try {
            exchange = webClientBuilder.build()
                    .get().uri(cfg.baseUrl() + "/banks/NG")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(body -> Map.entry(resp.statusCode().value(), body)))
                    .timeout(TEST_CONNECTION_TIMEOUT)
                    .block();
        } catch (Exception e) {
            ProviderFailure failure = mapBanksFailure(null, null, e);
            log.warn("flutterwave test-connection: unreachable code='{}' reason='{}' cause='{}'",
                    failure.code(), failure.message(), rootMessage(e));
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }
        if (exchange == null) {
            throw new ApiException("Flutterwave returned an empty response.",
                    HttpStatus.BAD_GATEWAY, "FLUTTERWAVE_FAILED");
        }

        int status = exchange.getKey();
        String body = exchange.getValue();
        if (status < 200 || status >= 300) {
            ProviderFailure failure = mapBanksFailure(status, body, null);
            log.warn("flutterwave test-connection: status={} code='{}' reason='{}' body='{}'",
                    status, failure.code(), failure.message(), truncate(body, 300));
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }

        Integer banksCount = null;
        try {
            @SuppressWarnings("unchecked")
            var parsed = (Map<String, Object>) objectMapper.readValue(body, Map.class);
            if (parsed.get("data") instanceof List<?> banks) {
                banksCount = banks.size();
            }
        } catch (Exception e) {
            log.warn("flutterwave test-connection: banks body was not JSON — treating as connected without bank detail");
        }
        String detail = banksCount != null
                ? "Connected to Flutterwave — " + banksCount + " Nigerian banks listed."
                : "Connected to Flutterwave.";
        log.info("flutterwave test-connection: ok banksCount='{}'", banksCount);
        return new FlutterwaveSettingsDtos.TestConnectionResponse(true, banksCount, detail);
    }

    /**
     * Maps a Flutterwave banks-list failure to its own outcome. Each
     * failure class is distinct — a rejected key (401), an unreachable
     * host and a rate limit never collapse into one generic reason. The
     * provider's own message is kept on the catch-all outcome; a missing
     * reason is a defect in this mapping, not something to paper over.
     * Pure function.
     */
    public static ProviderFailure mapBanksFailure(Integer status, String body, Exception error) {
        if (status == null) {
            String chain = causeChainText(error);
            if (chain.contains("UnknownHost") || chain.contains("Connection refused")
                    || chain.contains("connect timed out") || chain.contains("timed out")
                    || chain.contains("SocketTimeout") || chain.contains("ConnectException")) {
                return new ProviderFailure("FLUTTERWAVE_UNREACHABLE",
                        "Could not reach Flutterwave — check the connection and try again.");
            }
            String detail = error != null ? rootMessage(error) : null;
            if (detail == null || detail.isBlank()) detail = error == null ? "no response" : error.getClass().getSimpleName();
            if (detail.length() > 200) detail = detail.substring(0, 200);
            return new ProviderFailure("FLUTTERWAVE_FAILED", "Flutterwave could not be reached (" + detail + ").");
        }
        if (status == 401) {
            return new ProviderFailure("FLUTTERWAVE_AUTH_FAILED",
                    "Flutterwave rejected the secret key — check the key saved in the super admin panel.");
        }
        if (status == 403) {
            return new ProviderFailure("FLUTTERWAVE_FORBIDDEN",
                    "Flutterwave refused this key — it may not have access to this account.");
        }
        if (status == 404) {
            return new ProviderFailure("FLUTTERWAVE_NOT_FOUND",
                    "Flutterwave has no banks endpoint at this base URL — check the base URL.");
        }
        if (status == 429) {
            return new ProviderFailure("FLUTTERWAVE_RATE_LIMITED",
                    "Flutterwave is limiting requests right now — try again in a few minutes.");
        }
        String detail = providerDetail(body);
        if (status >= 500) {
            return new ProviderFailure("FLUTTERWAVE_FAILED",
                    detail != null ? "Flutterwave failed (" + detail + ")." : "Flutterwave failed — try again shortly.");
        }
        return new ProviderFailure("FLUTTERWAVE_REJECTED",
                detail != null ? "Flutterwave rejected the request (" + detail + ")." : "Flutterwave rejected the request.");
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

    /** The exception + cause chain as one text block, for the code scan in {@link #mapBanksFailure}. */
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
