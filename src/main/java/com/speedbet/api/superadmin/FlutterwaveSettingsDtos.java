package com.speedbet.api.superadmin;

import java.time.Instant;

/** Wire shapes for the Flutterwave settings (super-admin tab). The full secrets are never returned. */
public final class FlutterwaveSettingsDtos {

    private FlutterwaveSettingsDtos() {
    }

    public record SettingsResponse(
            boolean secretKeySet,
            String secretKeyMasked,
            String secretKeySource,
            boolean webhookHashSet,
            String webhookHashMasked,
            String webhookHashSource,
            String baseUrl,
            String webhookUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** All fields optional; a missing or blank field keeps the stored value. */
    public record UpdateSettingsRequest(
            String secretKey,
            String webhookHash) {
    }

    /** Result of the read-only test connection against the Flutterwave v3 API. */
    public record TestConnectionResponse(
            boolean ok,
            Integer banksCount,
            String detail) {
    }
}
