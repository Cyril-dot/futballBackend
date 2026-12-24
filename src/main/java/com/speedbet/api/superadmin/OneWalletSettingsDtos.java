package com.speedbet.api.superadmin;

import java.time.Instant;

/** Wire shapes for the One Wallet settings (super-admin panel). The full secret is never returned. */
public final class OneWalletSettingsDtos {

    private OneWalletSettingsDtos() {
    }

    /**
     * Super-admin view. {@code mode} is "test" / "live" from the key
     * prefix, null when no key is saved. {@code ghanaSelected} is true
     * while ONEWALLET is the single active Ghana gateway;
     * {@code nigeriaSelected} mirrors the master switch (Nigeria has no
     * gateway-select mechanism on this backend).
     */
    public record SettingsResponse(
            boolean configured,
            String maskedKey,
            String secretKeyMasked,
            boolean hasSecretKey,
            boolean enabled,
            String mode,
            String baseUrl,
            String webhookUrl,
            boolean ghanaSelected,
            boolean nigeriaSelected,
            String ghanaGateway,
            String nigeriaGateway,
            String activeGhanaGateway,
            Instant updatedAt,
            String updatedBy) {
    }

    /** All fields optional; a missing or blank field keeps the stored value. Fields save independently. */
    public record UpdateSettingsRequest(
            String secretKey,
            Boolean enabled,
            String baseUrl,
            String webhookUrl,
            String ghanaGateway,
            String nigeriaGateway) {
    }
}
