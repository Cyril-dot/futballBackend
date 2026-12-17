package com.speedbet.api.superadmin;

/** Wire shapes for the Velora settings (super-admin gateway panel). The full secret is never returned. */
public final class VeloraSettingsDtos {

    private VeloraSettingsDtos() {
    }

    public record SettingsResponse(
            boolean enabled,
            String baseUrl,
            String approvedDomain,
            String secretKeyMasked,
            boolean hasSecretKey,
            String callbackUrl) {
    }

    /** All fields optional; a missing or blank secret/domain keeps the stored value. Fields save independently. */
    public record UpdateSettingsRequest(
            String secretKey,
            String approvedDomain,
            Boolean enabled,
            String baseUrl) {
    }

    /** Result of the read-only test connection (GET {baseUrl}/businesses/me/). Never carries the secret. */
    public record TestConnectionResponse(
            boolean ok,
            String message) {
    }
}
