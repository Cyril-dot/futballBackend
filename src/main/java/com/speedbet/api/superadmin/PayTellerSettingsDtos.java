package com.speedbet.api.superadmin;

/** Wire shapes for the PayTeller settings (super-admin gateway panel). Full secrets are never returned. */
public final class PayTellerSettingsDtos {

    private PayTellerSettingsDtos() {
    }

    /**
     * Settings view: enabled plus a configured flag and masked form
     * per credential field (apiKey / merchantId / username /
     * webhookSecret). configured = apiKey + merchantId + username all
     * resolve; ready = enabled and configured. baseUrl is the
     * resolved API base; webhookUrl is the endpoint to register with
     * the provider for payment.successful / payment.failed events.
     */
    public record SettingsResponse(
            boolean enabled,
            boolean apiKeyConfigured,
            String apiKeyMasked,
            boolean merchantIdConfigured,
            String merchantIdMasked,
            boolean usernameConfigured,
            String usernameMasked,
            boolean webhookSecretConfigured,
            String webhookSecretMasked,
            boolean configured,
            boolean ready,
            String baseUrl,
            String webhookUrl) {
    }

    /**
     * Update: apiKey, merchantId, username and webhookSecret are
     * write-only — a missing or blank value keeps the stored one.
     * Fields save independently. A supplied merchantId must match
     * TTM-\d{8}.
     */
    public record UpdateSettingsRequest(
            Boolean enabled,
            String apiKey,
            String merchantId,
            String username,
            String webhookSecret,
            String baseUrl) {
    }

    /**
     * Result of the read-only test connection (GET
     * /payments/{probe-reference} with the stored credentials):
     * 401/403 = credentials rejected, 404 or any other definitive
     * answer = credentials accepted. providerStatus is the HTTP
     * status the provider answered, null when it never answered.
     * Never moves money, never carries a secret.
     */
    public record TestConnectionResponse(
            boolean ok,
            String message,
            Integer providerStatus) {
    }
}
