package com.speedbet.api.superadmin;

import java.time.Instant;

/** Wire shapes for the PayGate settings (super-admin tab). The full secrets are never returned. */
public final class PayGateSettingsDtos {

    private PayGateSettingsDtos() {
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

    /**
     * Result of the test-connection probe against the PayGate API.
     * PayGate documents no read-only endpoint, so the probe is a
     * deliberately invalid zero-amount create — see
     * PayGateSettingsService.testConnection.
     */
    public record TestConnectionResponse(
            boolean ok,
            String detail) {
    }
}
