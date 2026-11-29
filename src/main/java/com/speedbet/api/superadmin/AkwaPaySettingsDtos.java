package com.speedbet.api.superadmin;

import java.time.Instant;

/** Wire shapes for the AkwaPay settings (super-admin tab). The full secrets are never returned. */
public final class AkwaPaySettingsDtos {

    private AkwaPaySettingsDtos() {
    }

    public record SettingsResponse(
            boolean secretKeySet,
            String secretKeyMasked,
            String secretKeySource,
            boolean webhookSecretSet,
            String webhookSecretMasked,
            String webhookSecretSource,
            String baseUrl,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** All fields optional; a missing or blank field keeps the stored value. */
    public record UpdateSettingsRequest(
            String secretKey,
            String webhookSecret) {
    }

    /** Result of the read-only test connection against the ShinobiPay API. */
    public record TestConnectionResponse(
            boolean ok,
            String merchantId,
            String mode,
            String detail) {
    }
}
