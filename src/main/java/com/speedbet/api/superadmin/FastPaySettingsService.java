package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.payment.fastpay.FastPayClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

/**
 * Reads and writes the FastPay settings singleton (CrownBet Ghana
 * MoMo direct push). Stored value wins, env is the fallback
 * (FASTPAY_SECRET_KEY / FASTPAY_WEBHOOK_SECRET); both secrets are
 * AES-256-GCM encrypted at rest and only ever returned masked. The
 * rail ships OFF and is turned on from the panel once both secrets
 * are saved.
 *
 * Hot-path accessors never throw: a resolution failure (missing
 * table, undecryptable secret) reads as "not configured / disabled"
 * so a deposit or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FastPaySettingsService {

    public static final String DEFAULT_BASE_URL = "https://fastpay-neon.vercel.app";
    /** Webhook endpoint to register with FastPay — the live CrownBet backend. */
    public static final String DEFAULT_CALLBACK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/fastpay";

    private final FastPaySettingsRepository settings;
    private final FastPayClient client;

    @Value("${FASTPAY_SECRET_KEY:}")
    private String envSecretKey;

    @Value("${FASTPAY_WEBHOOK_SECRET:}")
    private String envWebhookSecret;

    @Value("${FASTPAY_BASE_URL:}")
    private String envBaseUrl;

    @Value("${FASTPAY_CALLBACK_URL:}")
    private String envCallbackUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The webhook URL to register with FastPay; FASTPAY_CALLBACK_URL overrides the live default. */
    public String callbackUrl() {
        String url = envCallbackUrl == null ? "" : envCallbackUrl.trim();
        return url.isBlank() ? DEFAULT_CALLBACK_URL : url;
    }

    /** One resolved snapshot. The secret is plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            String baseUrl,
            String secretKey,
            String webhookSecret,
            String callbackUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        FastPaySettings row = settings.findById(FastPaySettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = FastPaySettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());

        String storedWebhookSecret = null;
        if (row != null && row.getWebhookSecretEncrypted() != null
                && !row.getWebhookSecretEncrypted().isBlank()) {
            storedWebhookSecret = FastPaySettingsCrypto.decrypt(
                    jwtSecret, row.getWebhookSecretEncrypted());
        }
        String webhookSecret = (storedWebhookSecret != null && !storedWebhookSecret.isBlank())
                ? storedWebhookSecret
                : (envWebhookSecret == null ? "" : envWebhookSecret.trim());

        boolean enabled = row != null && row.getEnabled() != null && row.getEnabled();

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim()
                : (envBaseUrl == null || envBaseUrl.isBlank() ? DEFAULT_BASE_URL : envBaseUrl.trim());
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(enabled, baseUrl, secretKey, webhookSecret, callbackUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("fastpay settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Master switch. Never throws. */
    public boolean enabled() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Ready = enabled flag on and both secrets resolve. Never throws. */
    public boolean ready() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled()
                && cfg.secretKey() != null && !cfg.secretKey().isBlank()
                && cfg.webhookSecret() != null && !cfg.webhookSecret().isBlank();
    }

    /** Masked view for the panel — the full secret is never returned. */
    @Transactional(readOnly = true)
    public FastPaySettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new FastPaySettingsDtos.SettingsResponse(
                r.enabled(),
                r.secretKey() != null && !r.secretKey().isBlank(),
                FastPaySettingsCrypto.mask(r.secretKey()),
                r.webhookSecret() != null && !r.webhookSecret().isBlank(),
                FastPaySettingsCrypto.mask(r.webhookSecret()),
                r.baseUrl(),
                r.callbackUrl(),
                r.callbackUrl());
    }

    /**
     * Partial update: only supplied fields change, so each secret,
     * the enabled switch and the base URL save independently. A
     * blank/absent secret keeps the stored one — there is no way to
     * clear it from this endpoint.
     */
    @Transactional
    public FastPaySettingsDtos.SettingsResponse update(
            FastPaySettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = req.secretKey() != null && !req.secretKey().isBlank();
        String webhookSecret = req.webhookSecret() != null && !req.webhookSecret().isBlank()
                ? req.webhookSecret().trim()
                : (req.webhookSecretKey() == null ? null : req.webhookSecretKey().trim());
        boolean savingWebhookSecret = webhookSecret != null && !webhookSecret.isBlank();
        if ((savingSecret || savingWebhookSecret) && !FastPaySettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the FastPay secret on this server — no usable JWT secret is configured. "
                            + "Set JWT_SECRET to a real secret and restart the backend, then save the secret again.");
        }
        String baseUrl = null;
        if (req.baseUrl() != null && !req.baseUrl().isBlank()) {
            baseUrl = req.baseUrl().trim();
            while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://localhost")) {
                throw ApiException.badRequest("Base URL must start with https://");
            }
        }

        FastPaySettings row = settings.findById(FastPaySettings.SINGLETON_ID)
                .orElseGet(() -> FastPaySettings.builder().id(FastPaySettings.SINGLETON_ID).build());

        if (savingSecret) {
            row.setSecretKeyEncrypted(FastPaySettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (savingWebhookSecret) {
            row.setWebhookSecretEncrypted(FastPaySettingsCrypto.encrypt(jwtSecret, webhookSecret));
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
     * Read-only test connection: GET /health, then a verify probe
     * (GET /v1/charges/verify/cbfp-probe-...) with the stored secret
     * — a not-found answer proves the secret was accepted, 401/403
     * proves it was rejected. Never moves money, never returns a
     * secret. Failures return {ok:false, message} (provider message
     * verbatim when present) rather than an HTTP error, per the
     * panel contract.
     */
    public FastPaySettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "The stored FastPay secret cannot be decrypted with the current JWT secret — "
                            + "re-save the secrets in the super admin panel.", null);
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "No FastPay secret is set — save one in the super admin panel first.", null);
        }

        FastPayClient.Response health;
        try {
            health = client.health(cfg.baseUrl());
        } catch (FastPayClient.TimeoutException e) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "FastPay did not answer in time — try again shortly.", null);
        } catch (ApiException e) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "Could not reach FastPay at " + cfg.baseUrl()
                            + " — check the base URL and try again.", null);
        }
        if (health.status() < 200 || health.status() >= 300
                || FastPayClient.failed(health.body())) {
            String providerMessage = FastPayClient.errorMessage(health.body());
            log.warn("fastpay test-connection: health status={}", health.status());
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "FastPay health check failed (HTTP " + health.status() + ").",
                    null);
        }

        FastPayClient.Response probe;
        try {
            probe = client.verify(cfg.baseUrl(), cfg.secretKey(),
                    "cbfp-probe-" + java.util.UUID.randomUUID());
        } catch (FastPayClient.TimeoutException e) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "FastPay did not answer in time — try again shortly.", null);
        } catch (ApiException e) {
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    "Could not reach FastPay at " + cfg.baseUrl()
                            + " — check the base URL and try again.", null);
        }
        if (probe.status() == 401 || probe.status() == 403) {
            String providerMessage = FastPayClient.errorMessage(probe.body());
            log.warn("fastpay test-connection: verify probe status={}", probe.status());
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "FastPay is reachable but rejected the secret — check the secret saved in the super admin panel.",
                    null);
        }
        if (probe.status() >= 500) {
            String providerMessage = FastPayClient.errorMessage(probe.body());
            log.warn("fastpay test-connection: verify probe status={}", probe.status());
            return new FastPaySettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "FastPay failed (HTTP " + probe.status() + ") — try again shortly.",
                    null);
        }
        // Any other answer (404 / {status:false, not found} for the
        // probe reference) means the secret was accepted.
        Map<String, Object> healthData = FastPayClient.data(health.body());
        boolean webhookSet = cfg.webhookSecret() != null && !cfg.webhookSecret().isBlank();
        log.info("fastpay test-connection: ok webhookSecretConfigured={}", webhookSet);
        return new FastPaySettingsDtos.TestConnectionResponse(true,
                webhookSet ? "Connected to FastPay."
                        : "Connected to FastPay — webhook signing secret is not set yet.",
                healthData.isEmpty() ? null : healthData);
    }
}
