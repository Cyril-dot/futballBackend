package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.payment.payteller.PayTellerClient;
import com.speedbet.api.payment.payteller.PayTellerSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads and writes the PayTeller settings singleton (Ghana MoMo
 * direct push). Stored value wins, env is the fallback
 * (PAYTELLER_API_KEY / PAYTELLER_MERCHANT_ID / PAYTELLER_USERNAME /
 * PAYTELLER_WEBHOOK_SECRET); every credential is AES-256-GCM
 * encrypted at rest and only ever returned masked. The rail ships
 * OFF and is turned on from the panel once the credentials are saved.
 *
 * Hot-path accessors never throw: a resolution failure (missing
 * table, undecryptable secret) reads as "not configured / disabled"
 * so a deposit or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayTellerSettingsService {

    public static final String DEFAULT_BASE_URL = "https://paytelller.com/api/v1";
    /** Webhook endpoint to register with the provider — the live CrownBet backend. */
    public static final String DEFAULT_WEBHOOK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/payteller";

    private static final Pattern MERCHANT_ID_PATTERN = Pattern.compile("TTM-\\d{8}");

    private final PayTellerSettingsRepository settings;
    private final PayTellerClient client;

    @Value("${PAYTELLER_API_KEY:}")
    private String envApiKey;

    @Value("${PAYTELLER_MERCHANT_ID:}")
    private String envMerchantId;

    @Value("${PAYTELLER_USERNAME:}")
    private String envUsername;

    @Value("${PAYTELLER_WEBHOOK_SECRET:}")
    private String envWebhookSecret;

    @Value("${PAYTELLER_BASE_URL:}")
    private String envBaseUrl;

    @Value("${PAYTELLER_CALLBACK_URL:}")
    private String envCallbackUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The webhook URL to register with the provider; PAYTELLER_CALLBACK_URL overrides the live default. */
    public String webhookUrl() {
        String url = envCallbackUrl == null ? "" : envCallbackUrl.trim();
        return url.isBlank() ? DEFAULT_WEBHOOK_URL : url;
    }

    /** One resolved snapshot. Credentials are plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String merchantId,
            String username,
            String webhookSecret,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {

        /** Configured = apiKey + merchantId + username all resolve (webhook secret separate). */
        public boolean configured() {
            return nonBlank(apiKey) && nonBlank(merchantId) && nonBlank(username);
        }

        /** Ready = enabled flag on and configured. */
        public boolean ready() {
            return enabled && configured();
        }

        /** Client credentials bundle for one authenticated call. */
        public PayTellerClient.Credentials credentials() {
            return new PayTellerClient.Credentials(apiKey, merchantId, username);
        }

        private static boolean nonBlank(String value) {
            return value != null && !value.isBlank();
        }
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        PayTellerSettings row = settings.findById(PayTellerSettings.SINGLETON_ID).orElse(null);

        String apiKey = resolveField(row == null ? null : row.getApiKeyEncrypted(), envApiKey);
        String merchantId = resolveField(row == null ? null : row.getMerchantIdEncrypted(), envMerchantId);
        String username = resolveField(row == null ? null : row.getUsernameEncrypted(), envUsername);
        String webhookSecret = resolveField(
                row == null ? null : row.getWebhookSecretEncrypted(), envWebhookSecret);

        boolean enabled = row != null && row.getEnabled() != null && row.getEnabled();

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim()
                : (envBaseUrl == null || envBaseUrl.isBlank() ? DEFAULT_BASE_URL : envBaseUrl.trim());
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(enabled, baseUrl, apiKey, merchantId, username, webhookSecret,
                webhookUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    private String resolveField(String storedEncrypted, String envValue) {
        String stored = null;
        if (storedEncrypted != null && !storedEncrypted.isBlank()) {
            stored = PayTellerSettingsCrypto.decrypt(jwtSecret, storedEncrypted);
        }
        return (stored != null && !stored.isBlank())
                ? stored
                : (envValue == null ? "" : envValue.trim());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("payteller settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Master switch. Never throws. */
    public boolean enabled() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Configured = apiKey + merchantId + username all resolve. Never throws. */
    public boolean configured() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.configured();
    }

    /** Ready = enabled flag on and configured. Never throws. */
    public boolean ready() {
        Resolved cfg = resolvedOrNull();
        return cfg != null && cfg.ready();
    }

    /** Masked view for the panel — full secrets are never returned. */
    @Transactional(readOnly = true)
    public PayTellerSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new PayTellerSettingsDtos.SettingsResponse(
                r.enabled(),
                nonBlank(r.apiKey()), PayTellerSettingsCrypto.mask(r.apiKey()),
                nonBlank(r.merchantId()), PayTellerSettingsCrypto.mask(r.merchantId()),
                nonBlank(r.username()), PayTellerSettingsCrypto.mask(r.username()),
                nonBlank(r.webhookSecret()), PayTellerSettingsCrypto.mask(r.webhookSecret()),
                r.configured(), r.ready(),
                r.baseUrl(), r.webhookUrl());
    }

    /**
     * Partial update: only supplied fields change, so each credential,
     * the enabled switch and the base URL save independently. A
     * blank/absent credential keeps the stored one — there is no way
     * to clear it from this endpoint. A supplied merchantId must
     * match TTM-\d{8}.
     */
    @Transactional
    public PayTellerSettingsDtos.SettingsResponse update(
            PayTellerSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        String apiKey = blankToNull(req.apiKey());
        String merchantId = blankToNull(req.merchantId());
        String username = blankToNull(req.username());
        String webhookSecret = blankToNull(req.webhookSecret());
        boolean savingCredential = apiKey != null || merchantId != null
                || username != null || webhookSecret != null;

        if (merchantId != null && !MERCHANT_ID_PATTERN.matcher(merchantId).matches()) {
            throw ApiException.badRequest(
                    "Merchant ID must look like TTM-12345678 (TTM- plus 8 digits).");
        }
        if (savingCredential && !PayTellerSettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the PayTeller credentials on this server — no usable JWT secret is configured. "
                            + "Set JWT_SECRET to a real secret and restart the backend, then save the credentials again.");
        }
        String baseUrl = null;
        if (req.baseUrl() != null && !req.baseUrl().isBlank()) {
            baseUrl = req.baseUrl().trim();
            while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://localhost")) {
                throw ApiException.badRequest("Base URL must start with https://");
            }
        }

        PayTellerSettings row = settings.findById(PayTellerSettings.SINGLETON_ID)
                .orElseGet(() -> PayTellerSettings.builder().id(PayTellerSettings.SINGLETON_ID).build());

        if (apiKey != null) {
            row.setApiKeyEncrypted(PayTellerSettingsCrypto.encrypt(jwtSecret, apiKey));
        }
        if (merchantId != null) {
            row.setMerchantIdEncrypted(PayTellerSettingsCrypto.encrypt(jwtSecret, merchantId));
        }
        if (username != null) {
            row.setUsernameEncrypted(PayTellerSettingsCrypto.encrypt(jwtSecret, username));
        }
        if (webhookSecret != null) {
            row.setWebhookSecretEncrypted(PayTellerSettingsCrypto.encrypt(jwtSecret, webhookSecret));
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
        log.info("payteller settings: saved by {} enabled={}", updatedBy, row.getEnabled());
        return maskedView();
    }

    /**
     * Read-only test connection: GET /payments/{probe-reference} with
     * the stored credentials. The probe reference never exists, so a
     * 404 (or any other definitive non-auth answer) proves the
     * credentials were accepted, while 401/403 proves they were
     * rejected. Never moves money, never returns a secret. Failures
     * return {ok:false, message} rather than an HTTP error, per the
     * panel contract.
     */
    public PayTellerSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    "The stored PayTeller credentials cannot be decrypted with the current JWT secret — "
                            + "re-save them in the super admin panel.", null);
        }
        if (!cfg.configured()) {
            List<String> missing = new ArrayList<>();
            if (!nonBlank(cfg.apiKey())) missing.add("API key");
            if (!nonBlank(cfg.merchantId())) missing.add("merchant ID");
            if (!nonBlank(cfg.username())) missing.add("username");
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    "PayTeller is not configured yet — save the "
                            + String.join(", ", missing)
                            + " in the super admin panel first.", null);
        }

        String probeReference = "cbpt-probe-" + UUID.randomUUID().toString().replace("-", "");
        PayTellerClient.Response resp;
        try {
            resp = client.probe(cfg.baseUrl(), cfg.credentials(), probeReference);
        } catch (PayTellerClient.TimeoutException e) {
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    "PayTeller did not answer in time — try again shortly.", null);
        } catch (ApiException e) {
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    "Could not reach PayTeller at " + cfg.baseUrl()
                            + " — check the base URL and try again.", null);
        }

        int status = resp.status();
        String providerMessage = PayTellerClient.errorMessage(resp.body());
        if (status == 401 || status == 403) {
            log.warn("payteller test-connection: credentials rejected status={}", status);
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "PayTeller rejected the saved credentials (HTTP " + status
                                    + ") — check the API key, merchant ID and username.",
                    status);
        }
        if (status >= 500) {
            log.warn("payteller test-connection: provider status={}", status);
            return new PayTellerSettingsDtos.TestConnectionResponse(false,
                    providerMessage != null ? providerMessage
                            : "PayTeller test connection failed (HTTP " + status + ").",
                    status);
        }
        // 404 for the probe reference (or any other definitive
        // non-auth answer, merchant-limit 423 included) means the
        // credentials were accepted.
        log.info("payteller test-connection: ok providerStatus={}", status);
        String message = PayTellerSupport.isMerchantLimit(status, providerMessage)
                ? "Connected to PayTeller — but the merchant account is currently limited: "
                        + providerMessage
                : "Connected to PayTeller.";
        return new PayTellerSettingsDtos.TestConnectionResponse(true, message, status);
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim();
    }
}
