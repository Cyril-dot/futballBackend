package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Reads and writes the One Wallet settings singleton (MSport Ghana
 * MoMo / Nigeria bank+card rail). The secret key is set ONLY from the
 * super-admin panel, AES-256-GCM encrypted at rest and only ever
 * returned masked — there is deliberately no env fallback for the key
 * (owner rule: gateway keys are SA-panel-set, never env-compulsory).
 * The rail ships OFF and is turned on from the panel once the key is
 * saved; Ghana deposits additionally require ONEWALLET to be the
 * single active Ghana gateway (GhanaGatewayService).
 *
 * Hot-path accessors never throw: a resolution failure (missing table,
 * undecryptable secret) reads as "not configured / disabled" so a
 * deposit fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OneWalletSettingsService {

    public static final String DEFAULT_BASE_URL = "https://www.onenwallet.com/v1";
    /** Webhook URL One Wallet POSTs to when BACKEND_PUBLIC_URL is unset. */
    public static final String DEFAULT_WEBHOOK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/onewallet";

    private final OneWalletSettingsRepository settings;
    private final GhanaGatewaySettingsRepository ghanaGatewaySettings;

    @Value("${app.platform.backend-public-url:}")
    private String backendPublicUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** One resolved snapshot. The secret is plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            boolean nigeriaSelected,
            String baseUrl,
            String secretKey,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {

        public boolean configured() {
            return secretKey != null && !secretKey.isBlank();
        }

        public String mode() {
            return OneWalletSettingsCrypto.modeOf(secretKey);
        }
    }

    /** Resolve every field once (single row read). */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        OneWalletSettings row = settings.findById(OneWalletSettings.SINGLETON_ID).orElse(null);

        String secretKey = null;
        if (row != null && row.getSecretKeyEncrypted() != null
                && !row.getSecretKeyEncrypted().isBlank()) {
            secretKey = OneWalletSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }

        boolean enabled = row != null && Boolean.TRUE.equals(row.getEnabled());
        boolean nigeriaSelected = row != null && Boolean.TRUE.equals(row.getNigeriaSelected());

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim() : DEFAULT_BASE_URL;
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        String webhookUrl = row != null && row.getWebhookUrl() != null
                && !row.getWebhookUrl().isBlank()
                ? row.getWebhookUrl().trim() : defaultWebhookUrl();

        return new Resolved(enabled, nigeriaSelected, baseUrl, secretKey, webhookUrl,
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("onewallet settings: unreadable — treating as not configured: {}",
                    e.getMessage());
            return null;
        }
    }

    /** True when a secret key resolves. Never throws. */
    public boolean configured() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.configured();
    }

    /** Nigeria selection. Never throws. */
    public boolean nigeriaSelected() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.nigeriaSelected();
    }

    /** Master switch. Never throws. */
    public boolean enabled() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Ready = enabled and a secret key resolves. Never throws. */
    public boolean ready() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled() && cfg.configured();
    }

    /** The stored single-active Ghana gateway pick, or null. Never throws. */
    public String storedGhanaGateway() {
        try {
            return ghanaGatewaySettings.findById(GhanaGatewaySettings.SINGLETON_ID)
                    .map(GhanaGatewaySettings::getActiveGateway)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("onewallet settings: ghana gateway row unreadable: {}", e.getMessage());
            return null;
        }
    }

    /** Masked view for the panel — the full secret is never returned. */
    @Transactional(readOnly = true)
    public OneWalletSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        String active = storedGhanaGateway();
        String masked = OneWalletSettingsCrypto.mask(r.secretKey());
        return new OneWalletSettingsDtos.SettingsResponse(
                r.configured(),
                masked,
                masked,
                r.configured(),
                r.enabled(),
                r.mode(),
                r.baseUrl(),
                r.webhookUrl(),
                "ONEWALLET".equalsIgnoreCase(active == null ? "" : active.trim()),
                r.nigeriaSelected(),
                active == null || active.isBlank() ? "akwapay" : active.trim().toLowerCase(),
                r.nigeriaSelected() ? "onewallet" : "flutterwave",
                active,
                r.updatedAt(),
                r.updatedBy());
    }

    /**
     * Partial update: only supplied fields change, so the secret, the
     * enabled switch and the URLs each save independently. A
     * blank/absent secret keeps the stored one — there is no way to
     * clear it from this endpoint.
     */
    @Transactional
    public OneWalletSettingsDtos.SettingsResponse update(
            OneWalletSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = req.secretKey() != null && !req.secretKey().isBlank();
        String secretKey = savingSecret ? req.secretKey().trim() : null;
        if (savingSecret && OneWalletSettingsCrypto.modeOf(secretKey) == null) {
            throw ApiException.badRequest(
                    "That does not look like a One Wallet secret key — it should start with ok_test_ or ok_live_.");
        }
        String baseUrl = cleanHttpsUrl(req.baseUrl(), "base URL");
        String webhookUrl = cleanHttpsUrl(req.webhookUrl(), "webhook URL");

        OneWalletSettings row = settings.findById(OneWalletSettings.SINGLETON_ID)
                .orElseGet(() -> OneWalletSettings.builder()
                        .id(OneWalletSettings.SINGLETON_ID).build());
        if (savingSecret) {
            row.setSecretKeyEncrypted(OneWalletSettingsCrypto.encrypt(jwtSecret, secretKey));
        }
        if (req.enabled() != null) row.setEnabled(req.enabled());
        // Gateway selection saves in the same panel call: Ghana writes the
        // shared single-active pick, Nigeria writes this row's flag.
        // Selecting One Wallet for either country turns the rail on.
        if (req.ghanaGateway() != null && !req.ghanaGateway().isBlank()) {
            String pick = req.ghanaGateway().trim().toUpperCase().replaceAll("[\\s_-]", "");
            if (pick.equals("SHINOBIPAY")) pick = "AKWAPAY";
            if (!pick.equals("AKWAPAY") && !pick.equals("VELORA") && !pick.equals("ONEWALLET")) {
                throw ApiException.badRequest("Unknown Ghana gateway: " + req.ghanaGateway());
            }
            GhanaGatewaySettings gh = ghanaGatewaySettings.findById(GhanaGatewaySettings.SINGLETON_ID)
                    .orElseGet(() -> GhanaGatewaySettings.builder()
                            .id(GhanaGatewaySettings.SINGLETON_ID).build());
            gh.setActiveGateway(pick);
            ghanaGatewaySettings.save(gh);
            if (pick.equals("ONEWALLET")) row.setEnabled(true);
        }
        if (req.nigeriaGateway() != null && !req.nigeriaGateway().isBlank()) {
            String pick = req.nigeriaGateway().trim().toLowerCase().replaceAll("[\\s_-]", "");
            if (!pick.equals("onewallet") && !pick.equals("flutterwave")) {
                throw ApiException.badRequest("Unknown Nigeria gateway: " + req.nigeriaGateway());
            }
            row.setNigeriaSelected(pick.equals("onewallet"));
            if (pick.equals("onewallet")) row.setEnabled(true);
        }
        if (baseUrl != null) row.setBaseUrl(baseUrl);
        if (webhookUrl != null) row.setWebhookUrl(webhookUrl);
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        log.info("onewallet settings: saved by {} (secret {}, enabled={})",
                updatedBy, savingSecret ? "updated" : "unchanged", row.getEnabled());
        return maskedView();
    }

    private String defaultWebhookUrl() {
        String base = backendPublicUrl == null ? "" : backendPublicUrl.trim();
        if (base.isBlank()) return DEFAULT_WEBHOOK_URL;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/api/webhooks/onewallet";
    }

    /** Trimmed https URL without trailing slash, or null when not supplied. */
    private static String cleanHttpsUrl(String raw, String label) {
        if (raw == null || raw.isBlank()) return null;
        String url = raw.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.startsWith("https://") && !url.startsWith("http://localhost")) {
            throw ApiException.badRequest("The One Wallet " + label + " must start with https://");
        }
        return url;
    }
}
