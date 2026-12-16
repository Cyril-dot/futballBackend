package com.speedbet.api.superadmin;

/** Wire shapes for the PayMultiGateway settings (super-admin gateway panel). Full secrets are never returned. */
public final class PayMultiSettingsDtos {

    private PayMultiSettingsDtos() {
    }

    public record SettingsResponse(
            boolean enabled,
            String baseUrl,
            String secretKeyMasked,
            String webhookSecretMasked,
            boolean hasSecretKey,
            boolean hasWebhookSecret,
            String webhookUrl) {
    }

    /** All fields optional; a missing or blank secret keeps the stored value. Fields save independently. */
    public record UpdateSettingsRequest(
            String secretKey,
            String webhookSecret,
            Boolean enabled,
            String baseUrl) {
    }

    /** Result of the read-only test connection (GET {baseUrl}/balance). Never carries the key. */
    public record TestConnectionResponse(
            boolean ok,
            String message,
            String mode) {
    }
}
