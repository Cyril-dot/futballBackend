package com.speedbet.api.superadmin;

/** Wire shapes for the OpusTack Pay settings (super-admin gateway panel). The full secret is never returned. */
public final class OpusTackSettingsDtos {

    private OpusTackSettingsDtos() {
    }

    /**
     * Settings view: enabled + secretConfigured + secretMasked are the
     * contract fields; baseUrl/callbackUrl are additive (the callback
     * URL is what gets registered / sent on each charge).
     */
    public record SettingsResponse(
            boolean enabled,
            boolean secretConfigured,
            String secretMasked,
            String baseUrl,
            String callbackUrl) {
    }

    /**
     * Update: secretKey is write-only — a missing or blank secret
     * keeps the stored value. Fields save independently.
     */
    public record UpdateSettingsRequest(
            Boolean enabled,
            String secretKey,
            String baseUrl) {
    }

    /**
     * Result of the read-only test connection (GET /v1/balance).
     * balance carries the provider data object verbatim on success,
     * null otherwise. Never carries the secret.
     */
    public record TestConnectionResponse(
            boolean ok,
            String message,
            Object balance) {
    }
}
