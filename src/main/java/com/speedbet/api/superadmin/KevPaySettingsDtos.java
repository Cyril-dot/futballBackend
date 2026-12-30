package com.speedbet.api.superadmin;

/** Wire shapes for the kevPay settings (super-admin gateway panel). Full secrets are never returned. */
public final class KevPaySettingsDtos {

    private KevPaySettingsDtos() {
    }

    /**
     * Settings view: enabled + secretConfigured + secretMasked +
     * webhookSecretConfigured + webhookSecretMasked are the contract
     * fields; baseUrl/webhookUrl are additive (the webhook URL is the
     * endpoint registered with kevPay). webhookRegistrationError
     * carries the provider message when auto-registration failed on
     * the last save/test, null otherwise.
     */
    public record SettingsResponse(
            boolean enabled,
            boolean secretConfigured,
            String secretMasked,
            boolean webhookSecretConfigured,
            String webhookSecretMasked,
            String baseUrl,
            String callbackUrl,
            String webhookUrl,
            String webhookRegistrationError) {
    }

    /**
     * Update: secretKey and webhookSecret are write-only — a missing
     * or blank value keeps the stored one. webhookSecretKey is
     * accepted as an alias of webhookSecret. Fields save
     * independently.
     */
    public record UpdateSettingsRequest(
            Boolean enabled,
            String secretKey,
            String webhookSecret,
            String webhookSecretKey,
            String baseUrl) {
    }

    /**
     * Result of the read-only test connection (GET /v1/account with
     * the stored secret). account carries {merchant_id, mode} on
     * success, null otherwise. Never carries a secret.
     */
    public record TestConnectionResponse(
            boolean ok,
            String message,
            Object account) {
    }
}
