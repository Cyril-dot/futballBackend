package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.payment.opustack.OpusTackClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

/**
 * Reads and writes the OpusTack Pay settings singleton (CrownBet Ghana
 * MoMo direct push). Stored value wins, env is the fallback
 * (OPUSTACK_SECRET_KEY); the secret is AES-256-GCM encrypted at rest
 * and only ever returned masked. The rail ships OFF and is turned on
 * from the panel once the secret is saved.
 *
 * Hot-path accessors never throw: a resolution failure (missing table,
 * undecryptable secret) reads as "not configured / disabled" so a
 * deposit or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpusTackSettingsService {

    public static final String DEFAULT_BASE_URL = "https://opustack-pay-production.up.railway.app";
    /** Webhook OpusTack POSTs to (sent as callback_url on each charge) — the live CrownBet backend. */
    public static final String DEFAULT_CALLBACK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/opustack";

    private final OpusTackSettingsRepository settings;
    private final OpusTackClient client;

    @Value("${OPUSTACK_SECRET_KEY:}")
    private String envSecretKey;

    @Value("${OPUSTACK_BASE_URL:}")
    private String envBaseUrl;

    @Value("${OPUSTACK_CALLBACK_URL:}")
    private String envCallbackUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The callback URL sent on each charge; OPUSTACK_CALLBACK_URL overrides the live default. */
    public String callbackUrl() {
        String url = envCallbackUrl == null ? "" : envCallbackUrl.trim();
        return url.isBlank() ? DEFAULT_CALLBACK_URL : url;
    }

    /** One resolved snapshot. The secret is plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            String baseUrl,
            String secretKey,
            String callbackUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        OpusTackSettings row = settings.findById(OpusTackSettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = OpusTackSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = (storedSecret != null && !storedSecret.isBlank())
                ? storedSecret
                : (envSecretKey == null ? "" : envSecretKey.trim());

        boolean enabled = row != null && row.getEnabled() != null && row.getEnabled();

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim()
                : (envBaseUrl == null || envBaseUrl.isBlank() ? DEFAULT_BASE_URL : envBaseUrl.trim());
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(enabled, baseUrl, secretKey, callbackUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("opustack settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Master switch. Never throws. */
    public boolean enabled() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Ready = enabled flag on and a secret resolves. Never throws. */
    public boolean ready() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled()
                && cfg.secretKey() != null && !cfg.secretKey().isBlank();
    }

    /** Masked view for the panel — the full secret is never returned. */
    @Transactional(readOnly = true)
    public OpusTackSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new OpusTackSettingsDtos.SettingsResponse(
                r.enabled(),
                r.secretKey() != null && !r.secretKey().isBlank(),
                OpusTackSettingsCrypto.mask(r.secretKey()),
                r.baseUrl(),
                r.callbackUrl());
    }

    /**
     * Partial update: only supplied fields change, so the secret, the
     * enabled switch and the base URL each save independently. A
     * blank/absent secret keeps the stored one — there is no way to
     * clear it from this endpoint.
     */
    @Transactional
    public OpusTackSettingsDtos.SettingsResponse update(
            OpusTackSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = req.secretKey() != null && !req.secretKey().isBlank();
        if (savingSecret && !OpusTackSettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the OpusTack Pay secret on this server — no usable JWT secret is configured. "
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

        OpusTackSettings row = settings.findById(OpusTackSettings.SINGLETON_ID)
                .orElseGet(() -> OpusTackSettings.builder().id(OpusTackSettings.SINGLETON_ID).build());

        if (savingSecret) {
            row.setSecretKeyEncrypted(OpusTackSettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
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
     * Read-only test connection: GET /v1/balance with the stored
     * secret. Never moves money, never returns the secret. Failures
     * return {ok:false, message} (provider message verbatim when
     * present) rather than an HTTP error, per the panel contract.
     */
    public OpusTackSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new OpusTackSettingsDtos.TestConnectionResponse(false,
                    "The stored OpusTack Pay secret cannot be decrypted with the current JWT secret — "
                            + "re-save the secret in the super admin panel.", null);
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            return new OpusTackSettingsDtos.TestConnectionResponse(false,
                    "No OpusTack Pay secret is set — save one in the super admin panel first.", null);
        }

        OpusTackClient.Response resp;
        try {
            resp = client.balance(cfg.baseUrl(), cfg.secretKey());
        } catch (OpusTackClient.TimeoutException e) {
            return new OpusTackSettingsDtos.TestConnectionResponse(false,
                    "OpusTack Pay did not answer in time — try again shortly.", null);
        } catch (ApiException e) {
            return new OpusTackSettingsDtos.TestConnectionResponse(false,
                    "Could not reach OpusTack Pay at " + cfg.baseUrl()
                            + " — check the base URL and try again.", null);
        }

        if (resp.status() >= 200 && resp.status() < 300) {
            Map<String, Object> data = OpusTackClient.data(resp.body());
            log.info("opustack test-connection: ok");
            return new OpusTackSettingsDtos.TestConnectionResponse(true,
                    "Connected to OpusTack Pay.", data.isEmpty() ? null : data);
        }
        String providerMessage = OpusTackClient.errorMessage(resp.body());
        String message = providerMessage != null ? providerMessage : switch (resp.status()) {
            case 401, 403 -> "OpusTack Pay is reachable but rejected the secret — check the secret saved in the super admin panel.";
            case 429 -> "OpusTack Pay is limiting requests right now — try again in a few minutes.";
            default -> resp.status() >= 500
                    ? "OpusTack Pay failed (HTTP " + resp.status() + ") — try again shortly."
                    : "OpusTack Pay rejected the request (HTTP " + resp.status() + ").";
        };
        log.warn("opustack test-connection: status={}", resp.status());
        return new OpusTackSettingsDtos.TestConnectionResponse(false, message, null);
    }
}
