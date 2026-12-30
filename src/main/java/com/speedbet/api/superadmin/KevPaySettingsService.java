package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.payment.kevpay.KevPayClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

/**
 * Reads and writes the KevPay settings singleton (CrownBet Ghana
 * MoMo direct push). Stored value wins, env is the fallback
 * (KEVPAY_SECRET_KEY / KEVPAY_WEBHOOK_SECRET); both secrets are
 * AES-256-GCM encrypted at rest and only ever returned masked. The
 * rail ships OFF and is turned on from the panel once the secret
 * key is saved (the webhook secret auto-registers).
 *
 * Hot-path accessors never throw: a resolution failure (missing
 * table, undecryptable secret) reads as "not configured / disabled"
 * so a deposit or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KevPaySettingsService {

    public static final String DEFAULT_BASE_URL = "https://fastpayapi.onrender.com";
    /** Webhook endpoint to register with KevPay — the live CrownBet backend. */
    public static final String DEFAULT_CALLBACK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/kevpay";

    private final KevPaySettingsRepository settings;
    private final KevPayClient client;

    @Value("${KEVPAY_SECRET_KEY:}")
    private String envSecretKey;

    @Value("${KEVPAY_WEBHOOK_SECRET:}")
    private String envWebhookSecret;

    @Value("${KEVPAY_BASE_URL:}")
    private String envBaseUrl;

    @Value("${KEVPAY_CALLBACK_URL:}")
    private String envCallbackUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The webhook URL to register with KevPay; KEVPAY_CALLBACK_URL overrides the live default. */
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
        KevPaySettings row = settings.findById(KevPaySettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = KevPaySettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());

        String storedWebhookSecret = null;
        if (row != null && row.getWebhookSecretEncrypted() != null
                && !row.getWebhookSecretEncrypted().isBlank()) {
            storedWebhookSecret = KevPaySettingsCrypto.decrypt(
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
            log.warn("kevpay settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Master switch. Never throws. */
    public boolean enabled() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Ready = enabled flag on and the secret key resolves (webhook secret auto-registers). Never throws. */
    public boolean ready() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled()
                && cfg.secretKey() != null && !cfg.secretKey().isBlank();
    }

    /** Masked view for the panel — the full secret is never returned. */
    @Transactional(readOnly = true)
    public KevPaySettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new KevPaySettingsDtos.SettingsResponse(
                r.enabled(),
                r.secretKey() != null && !r.secretKey().isBlank(),
                KevPaySettingsCrypto.mask(r.secretKey()),
                r.webhookSecret() != null && !r.webhookSecret().isBlank(),
                KevPaySettingsCrypto.mask(r.webhookSecret()),
                r.baseUrl(),
                r.callbackUrl(),
                r.callbackUrl(),
                null);
    }

    /**
     * Partial update: only supplied fields change, so each secret,
     * the enabled switch and the base URL save independently. A
     * blank/absent secret keeps the stored one — there is no way to
     * clear it from this endpoint.
     */
    @Transactional
    public KevPaySettingsDtos.SettingsResponse update(
            KevPaySettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = req.secretKey() != null && !req.secretKey().isBlank();
        String webhookSecret = req.webhookSecret() != null && !req.webhookSecret().isBlank()
                ? req.webhookSecret().trim()
                : (req.webhookSecretKey() == null ? null : req.webhookSecretKey().trim());
        boolean savingWebhookSecret = webhookSecret != null && !webhookSecret.isBlank();
        if ((savingSecret || savingWebhookSecret) && !KevPaySettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the KevPay secret on this server — no usable JWT secret is configured. "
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

        KevPaySettings row = settings.findById(KevPaySettings.SINGLETON_ID)
                .orElseGet(() -> KevPaySettings.builder().id(KevPaySettings.SINGLETON_ID).build());

        if (savingSecret) {
            row.setSecretKeyEncrypted(KevPaySettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (savingWebhookSecret) {
            row.setWebhookSecretEncrypted(KevPaySettingsCrypto.encrypt(jwtSecret, webhookSecret));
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

        // Auto-register the webhook endpoint when a secret key was
        // just saved (new/rotated merchant) or no webhook secret is
        // stored yet — unless the admin pasted one manually in this
        // same save (manual value wins). Failure never breaks the
        // save: the provider message rides back in the response and
        // the manual webhook-secret field stays as fallback.
        String registrationError = null;
        Resolved after = resolvedOrNull();
        boolean webhookMissing = after == null || after.webhookSecret() == null
                || after.webhookSecret().isBlank();
        if (!savingWebhookSecret && (savingSecret || webhookMissing)
                && after != null && after.secretKey() != null && !after.secretKey().isBlank()) {
            registrationError = registerWebhook(after, updatedBy);
        }
        KevPaySettingsDtos.SettingsResponse view = maskedView();
        if (registrationError == null) return view;
        return new KevPaySettingsDtos.SettingsResponse(
                view.enabled(), view.secretConfigured(), view.secretMasked(),
                view.webhookSecretConfigured(), view.webhookSecretMasked(),
                view.baseUrl(), view.callbackUrl(), view.webhookUrl(),
                registrationError);
    }

    /**
     * Register our webhook endpoint with kevPay
     * (POST /v1/webhook_endpoints {url}) and store the returned
     * whsec_ encrypted. Returns null on success, else the provider
     * message verbatim (or a plain unreachable note). Never throws,
     * never logs a secret.
     */
    @Transactional
    public String registerWebhook(Resolved cfg, String updatedBy) {
        KevPayClient.Response resp;
        try {
            resp = client.registerWebhook(cfg.baseUrl(), cfg.secretKey(), cfg.callbackUrl());
        } catch (KevPayClient.TimeoutException e) {
            return "Webhook registration timed out — save again or paste the webhook secret manually.";
        } catch (ApiException e) {
            return "Could not reach kevPay to register the webhook — paste the webhook secret manually.";
        }
        Map<String, Object> data = KevPayClient.data(resp.body());
        Object secret = data.get("secret");
        if (resp.status() < 200 || resp.status() >= 300 || KevPayClient.failed(resp.body())
                || secret == null || secret.toString().isBlank()) {
            String message = KevPayClient.errorMessage(resp.body());
            log.warn("kevpay settings: webhook registration status={}", resp.status());
            return message != null ? message
                    : "Webhook registration failed (HTTP " + resp.status()
                            + ") — paste the webhook secret manually.";
        }
        if (!KevPaySettingsCrypto.keyUsable(jwtSecret)) {
            return "Webhook registered but its secret cannot be stored — no usable JWT secret is configured.";
        }
        KevPaySettings row = settings.findById(KevPaySettings.SINGLETON_ID)
                .orElseGet(() -> KevPaySettings.builder().id(KevPaySettings.SINGLETON_ID).build());
        row.setWebhookSecretEncrypted(
                KevPaySettingsCrypto.encrypt(jwtSecret, secret.toString().trim()));
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        log.info("kevpay settings: webhook endpoint registered, secret stored");
        return null;
    }

    /**
     * Read-only test connection: GET /v1/account with the stored
     * secret — 200 {merchant_id, mode} proves the secret was
     * accepted, 401/403 proves it was rejected. When connected and
     * no webhook secret is stored yet, the webhook endpoint is
     * auto-registered and its whsec_ stored. Never moves money,
     * never returns a secret. Failures return {ok:false, message}
     * (provider message verbatim when present) rather than an HTTP
     * error, per the panel contract.
     */
    public KevPaySettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new KevPaySettingsDtos.TestConnectionResponse(false,
                    "The stored kevPay secret cannot be decrypted with the current JWT secret — "
                            + "re-save the secrets in the super admin panel.", null);
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            return new KevPaySettingsDtos.TestConnectionResponse(false,
                    "No kevPay secret is set — save one in the super admin panel first.", null);
        }

        KevPayClient.Response account;
        try {
            account = client.account(cfg.baseUrl(), cfg.secretKey());
        } catch (KevPayClient.TimeoutException e) {
            return new KevPaySettingsDtos.TestConnectionResponse(false,
                    "kevPay did not answer in time — try again shortly.", null);
        } catch (ApiException e) {
            return new KevPaySettingsDtos.TestConnectionResponse(false,
                    "Could not reach kevPay at " + cfg.baseUrl()
                            + " — check the base URL and try again.", null);
        }
        if (account.status() < 200 || account.status() >= 300
                || KevPayClient.failed(account.body())) {
            String providerMessage = KevPayClient.errorMessage(account.body());
            log.warn("kevpay test-connection: account status={}", account.status());
            return new KevPaySettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "kevPay test connection failed (HTTP " + account.status() + ").",
                    null);
        }

        boolean webhookSet = cfg.webhookSecret() != null && !cfg.webhookSecret().isBlank();
        String registrationError = null;
        if (!webhookSet) {
            registrationError = registerWebhook(cfg, cfg.updatedBy());
            webhookSet = registrationError == null;
        }
        Map<String, Object> accountData = KevPayClient.data(account.body());
        log.info("kevpay test-connection: ok webhookSecretConfigured={}", webhookSet);
        String message = webhookSet
                ? "Connected to kevPay."
                : "Connected to kevPay — webhook registration failed: " + registrationError;
        return new KevPaySettingsDtos.TestConnectionResponse(true, message,
                accountData.isEmpty() ? null : accountData);
    }
}
