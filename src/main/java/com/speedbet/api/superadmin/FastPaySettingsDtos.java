package com.speedbet.api.superadmin;

/** Wire shapes for the FastPay settings (super-admin gateway panel). Full secrets are never returned. */
public final class FastPaySettingsDtos {

    private FastPaySettingsDtos() {
    }

    /**
     * Settings view: enabled + secretConfigured + secretMasked +
     * webhookSecretConfigured + webhookSecretMasked are the contract
     * fields; baseUrl/callbackUrl are additive (the callback URL is
     * the webhook endpoint to register with FastPay).
     */
    public record SettingsResponse(
            boolean enabled,
            boolean secretConfigured,
            String secretMasked,
            boolean webhookSecretConfigured,
            String webhookSecretMasked,
            String baseUrl,
            String callbackUrl,
            String webhookUrl) {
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
     * Result of the read-only test connection (GET /health, then a
     * verify probe with the stored secret). health carries the
     * provider health object verbatim on success, null otherwise.
     * Never carries a secret.
     */
    public record TestConnectionResponse(
            boolean ok,
            String message,
            Object health) {
    }
}
