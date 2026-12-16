package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.time.Instant;

/**
 * Reads and writes the PayMultiGateway settings singleton (CrownBet Ghana
 * MoMo rail). Mirrors FlutterwaveSettingsService: stored value wins, env
 * (app.paymulti.*) is the fallback, secrets are AES-256-GCM encrypted at
 * rest and only ever returned masked. Unlike Flutterwave, the enabled
 * switch and the base URL are stored too — the rail ships OFF and is
 * turned on from the panel once keys are saved.
 *
 * Hot-path accessors never throw: a resolution failure (missing table,
 * undecryptable secret) reads as "not configured / disabled" so a deposit
 * or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayMultiSettingsService {

    public static final String DEFAULT_BASE_URL = "https://paymultigateway.com/api/v1";
    /** Fallback only — the live value comes from BACKEND_PUBLIC_URL. */
    public static final String DEFAULT_WEBHOOK_URL =
            "https://futballbackend-903j.onrender.com/api/webhooks/paymulti";

    private static final Duration TEST_CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final PayMultiSettingsRepository settings;
    private final WebClient.Builder webClientBuilder;

    @Value("${app.paymulti.secret-key:}")
    private String envSecretKey;

    @Value("${app.paymulti.webhook-secret:}")
    private String envWebhookSecret;

    @Value("${app.paymulti.base-url:}")
    private String envBaseUrl;

    @Value("${app.paymulti.enabled:false}")
    private boolean envEnabled;

    @Value("${app.platform.backend-public-url:}")
    private String backendPublicUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The webhook URL this backend listens on, from BACKEND_PUBLIC_URL. */
    public String webhookUrl() {
        String base = backendPublicUrl == null ? "" : backendPublicUrl.trim();
        if (base.isBlank()) return DEFAULT_WEBHOOK_URL;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/api/webhooks/paymulti";
    }

    /** One resolved snapshot. Secrets are plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            String baseUrl,
            String secretKey,
            String webhookSecret,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        PayMultiSettings row = settings.findById(PayMultiSettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = PayMultiSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());

        String storedWebhook = null;
        if (row != null && row.getWebhookSecretEncrypted() != null && !row.getWebhookSecretEncrypted().isBlank()) {
            storedWebhook = PayMultiSettingsCrypto.decrypt(jwtSecret, row.getWebhookSecretEncrypted());
        }
        String webhookSecret = (storedWebhook != null && !storedWebhook.isBlank())
                ? storedWebhook
                : (envWebhookSecret == null ? "" : envWebhookSecret.trim());

        boolean enabled = row != null && row.getEnabled() != null ? row.getEnabled() : envEnabled;

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim()
                : (envBaseUrl == null || envBaseUrl.isBlank() ? DEFAULT_BASE_URL : envBaseUrl.trim());
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(enabled, baseUrl, secretKey, webhookSecret, webhookUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("paymulti settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Masked view for the panel — the full secrets are never returned. */
    @Transactional(readOnly = true)
    public PayMultiSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new PayMultiSettingsDtos.SettingsResponse(
                r.enabled(),
                r.baseUrl(),
                PayMultiSettingsCrypto.mask(r.secretKey()),
                PayMultiSettingsCrypto.mask(r.webhookSecret()),
                r.secretKey() != null && !r.secretKey().isBlank(),
                r.webhookSecret() != null && !r.webhookSecret().isBlank(),
                r.webhookUrl());
    }

    /**
     * Partial update: only supplied fields change, so the secret key, the
     * webhook secret, the enabled switch and the base URL each save
     * independently. A blank/absent secret keeps the stored one — there is
     * no way to clear a secret from this endpoint.
     */
    @Transactional
    public PayMultiSettingsDtos.SettingsResponse update(
            PayMultiSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = (req.secretKey() != null && !req.secretKey().isBlank())
                || (req.webhookSecret() != null && !req.webhookSecret().isBlank());
        if (savingSecret && !PayMultiSettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the PayMulti key on this server — no usable JWT secret is configured. "
                            + "Set JWT_SECRET to a real secret and restart the backend, then save the key again.");
        }
        String baseUrl = null;
        if (req.baseUrl() != null && !req.baseUrl().isBlank()) {
            baseUrl = req.baseUrl().trim();
            while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://localhost")) {
                throw ApiException.badRequest("Base URL must start with https://");
            }
        }

        PayMultiSettings row = settings.findById(PayMultiSettings.SINGLETON_ID)
                .orElseGet(() -> PayMultiSettings.builder().id(PayMultiSettings.SINGLETON_ID).build());

        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            row.setSecretKeyEncrypted(PayMultiSettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (req.webhookSecret() != null && !req.webhookSecret().isBlank()) {
            row.setWebhookSecretEncrypted(PayMultiSettingsCrypto.encrypt(jwtSecret, req.webhookSecret().trim()));
        }
        if (req.enabled() != null) {
            row.setEnabled(req.enabled());
        }
        if (baseUrl != null) {
            row.setBaseUrl(baseUrl);
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }

    /**
     * Read-only test connection: GET {baseUrl}/balance with the stored key.
     * Never moves money, never returns the key. Every failure class gets
     * its own message (no key / key rejected / forbidden / wrong base URL /
     * rate limited / unreachable / provider error) as {ok:false, message}
     * rather than an HTTP error, per the panel contract.
     */
    public PayMultiSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new PayMultiSettingsDtos.TestConnectionResponse(false,
                    "The stored PayMulti key cannot be decrypted with the current JWT secret — "
                            + "re-save the key in the super admin panel.", null);
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            return new PayMultiSettingsDtos.TestConnectionResponse(false,
                    "No PayMulti secret key is set — save one in the super admin panel first.", null);
        }
        String mode = cfg.secretKey().startsWith("sk_live_") ? "live"
                : cfg.secretKey().startsWith("sk_test_") ? "test" : null;

        Integer status;
        String body;
        try {
            var exchange = webClientBuilder.build()
                    .get().uri(cfg.baseUrl() + "/balance")
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty("")
                            .map(b -> java.util.Map.entry(resp.statusCode().value(), b)))
                    .timeout(TEST_CONNECTION_TIMEOUT)
                    .block();
            if (exchange == null) {
                return new PayMultiSettingsDtos.TestConnectionResponse(false,
                        "PayMulti returned an empty response.", mode);
            }
            status = exchange.getKey();
            body = exchange.getValue();
        } catch (Exception e) {
            log.warn("paymulti test-connection: unreachable cause='{}'", rootMessage(e));
            return new PayMultiSettingsDtos.TestConnectionResponse(false,
                    "Could not reach PayMulti at " + cfg.baseUrl()
                            + " — check the base URL and try again.", mode);
        }

        if (status >= 200 && status < 300) {
            log.info("paymulti test-connection: ok mode='{}'", mode);
            return new PayMultiSettingsDtos.TestConnectionResponse(true,
                    "Connected to PayMulti" + (mode != null ? " (" + mode + " key)" : "") + ".", mode);
        }
        String providerMessage = providerErrorMessage(body);
        String message = switch (status) {
            case 401 -> "PayMulti rejected the secret key — check the key saved in the super admin panel.";
            case 403 -> "PayMulti refused this key — it may not have access to this account.";
            case 404 -> "No balance endpoint at this base URL — check the base URL (expected "
                    + DEFAULT_BASE_URL + ").";
            case 429 -> "PayMulti is limiting requests right now — try again in a few minutes.";
            default -> status >= 500
                    ? "PayMulti failed (HTTP " + status + ")"
                            + (providerMessage != null ? ": " + providerMessage : " — try again shortly.")
                    : "PayMulti rejected the request (HTTP " + status + ")"
                            + (providerMessage != null ? ": " + providerMessage : ".");
        };
        log.warn("paymulti test-connection: status={} message='{}'", status, message);
        return new PayMultiSettingsDtos.TestConnectionResponse(false, message, mode);
    }

    /** error.message from a PayMulti error body ({error:{code,message,...}}), truncated; null when unreadable. */
    static String providerErrorMessage(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            int msgIdx = body.indexOf("\"message\"");
            if (msgIdx < 0) return null;
            int colon = body.indexOf(':', msgIdx);
            int openQuote = body.indexOf('"', colon);
            int closeQuote = openQuote < 0 ? -1 : body.indexOf('"', openQuote + 1);
            if (openQuote < 0 || closeQuote < 0) return null;
            String msg = body.substring(openQuote + 1, closeQuote).trim();
            if (msg.isBlank()) return null;
            return msg.length() > 200 ? msg.substring(0, 200) : msg;
        } catch (Exception e) {
            return null;
        }
    }

    private static String rootMessage(Exception e) {
        String last = null;
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) last = t.getMessage();
            t = t.getCause();
        }
        return last;
    }
}
