package com.speedbet.api.superadmin;

import java.time.Instant;

/** Wire shapes for the SMTP settings (super-admin tab). The full app password is never returned. */
public final class SmtpSettingsDtos {

    private SmtpSettingsDtos() {
    }

    public record SettingsResponse(
            String host,
            int port,
            String username,
            boolean passwordSet,
            String passwordMasked,
            String passwordSource,
            String fromAddress,
            boolean enabled,
            Instant updatedAt,
            String updatedBy) {
    }

    /** All fields optional; a missing or blank field keeps the stored value (except enabled, which is set as given when present — and forced on when the save leaves credentials in place). */
    public record UpdateSettingsRequest(
            String host,
            Integer port,
            String username,
            String password,
            String fromAddress,
            Boolean enabled) {
    }
}
