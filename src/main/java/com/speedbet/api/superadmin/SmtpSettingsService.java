package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Reads and writes the SMTP settings singleton. Every read resolves
 * stored-value-else-env, so behaviour never changes until a super admin
 * deliberately saves a value in the panel. The Gmail app password is
 * stored AES-256-GCM encrypted and is never returned in full — only its
 * mask. {@link #configured()} is THE single gate the whole email
 * verification system consults (replacing the old Reoon gate): the
 * switch must be ON and a username + password must resolve (stored or
 * env). The switch is ON by default — a fresh row with credentials
 * resolves enabled, and a save that leaves credentials in place does
 * not touch the switch — but once the super admin flips it OFF it
 * stays off until they flip it back: saving credentials never
 * re-enables it.
 */
@Service
@RequiredArgsConstructor
public class SmtpSettingsService {

    public static final String DEFAULT_HOST = "smtp.gmail.com";
    public static final int DEFAULT_PORT = 587;

    private final SmtpSettingsRepository settings;

    /** Env fallbacks — the same defaults as application.properties (app.smtp.*). */
    @Value("${app.smtp.host:smtp.gmail.com}")
    private String envHost;

    @Value("${app.smtp.port:587}")
    private int envPort;

    @Value("${app.smtp.username:}")
    private String envUsername;

    @Value("${app.smtp.password:}")
    private String envPassword;

    @Value("${app.smtp.from:}")
    private String envFrom;

    @Value("${app.smtp.enabled:false}")
    private boolean envEnabled;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** One resolved snapshot: the SMTP connection, where the password came from, and the switch. */
    public record Resolved(
            String host,
            int port,
            String username,
            String password,
            String passwordSource,
            String fromAddress,
            boolean enabled,
            Instant updatedAt,
            String updatedBy) {
    }

    /** Resolve once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        SmtpSettings row = settings.findById(SmtpSettings.SINGLETON_ID).orElse(null);

        String host = row != null && row.getHost() != null && !row.getHost().isBlank()
                ? row.getHost().trim() : (envHost == null || envHost.isBlank() ? DEFAULT_HOST : envHost.trim());
        int port = row != null && row.getPort() != null ? row.getPort() : envPort;
        String username = row != null && row.getUsername() != null && !row.getUsername().isBlank()
                ? row.getUsername().trim() : (envUsername == null ? "" : envUsername.trim());

        String storedPassword = null;
        if (row != null && row.getPasswordEncrypted() != null && !row.getPasswordEncrypted().isBlank()) {
            storedPassword = SmtpSettingsCrypto.decrypt(jwtSecret, row.getPasswordEncrypted());
        }
        String password = (storedPassword != null && !storedPassword.isBlank())
                ? storedPassword
                : (envPassword == null ? "" : envPassword);
        String passwordSource = storedPassword != null ? "stored"
                : (!password.isBlank() ? "env" : "none");

        String from = row != null && row.getFromAddress() != null && !row.getFromAddress().isBlank()
                ? row.getFromAddress().trim()
                : (envFrom == null || envFrom.isBlank() ? username : envFrom.trim());

        // The switch: a stored value wins. Never set (no row yet, or a
        // row saved before the switch existed) resolves ON whenever
        // credentials are present — on by default — and OFF otherwise.
        // Once the super admin flips it off, the stored false wins and
        // no credential save ever re-enables it.
        boolean enabled = row != null && row.getEnabled() != null
                ? row.getEnabled()
                : (envEnabled || (!username.isBlank() && !password.isBlank()));

        return new Resolved(
                host, port, username, password, passwordSource, from, enabled,
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /**
     * True when the switch is ON and a username + password resolve
     * (stored or env). The switch gates the whole system: OFF means
     * dormant — no codes at signup, no verify popups, no money blocks,
     * no deadlines. NEVER throws: resolving the settings reads the DB
     * and may decrypt a stored password — either can fail (missing
     * table, undecryptable password) and a failure here must never 500
     * a login or a request. Any resolution failure reads as
     * "not configured" (fail open — the system is dormant); the next
     * call retries. With no credentials resolving anywhere the
     * system stays dormant and signup works without a code — mail
     * cannot be sent without an account.
     */
    public boolean configured() {
        try {
            var resolved = resolved();
            return resolved.enabled()
                    && resolved.username() != null && !resolved.username().isBlank()
                    && resolved.password() != null && !resolved.password().isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /** Masked view for the panel — the full password is never returned. */
    @Transactional(readOnly = true)
    public SmtpSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new SmtpSettingsDtos.SettingsResponse(
                r.host(),
                r.port(),
                r.username(),
                !r.password().isBlank(),
                SmtpSettingsCrypto.mask(r.password()),
                r.passwordSource(),
                r.fromAddress(),
                r.enabled(),
                r.updatedAt(), r.updatedBy());
    }

    /**
     * Partial update: only non-blank fields are stored, the rest keep
     * their stored value. A blank password field keeps the existing
     * stored password — there is no way to clear it from this endpoint.
     * {@code enabled}, when present, is set as given and gates the
     * whole system; when absent the stored value is kept. A save
     * never flips the switch by itself: credentials saved while the
     * switch is OFF leave it OFF, and a fresh row with credentials
     * resolves ON by default (see {@link #resolved()}). Throws 400
     * with a plain message on any validation failure.
     */
    @Transactional
    public SmtpSettingsDtos.SettingsResponse update(
            SmtpSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        SmtpSettings row = settings.findById(SmtpSettings.SINGLETON_ID)
                .orElseGet(() -> SmtpSettings.builder().id(SmtpSettings.SINGLETON_ID).build());

        if (req.host() != null && !req.host().isBlank()) {
            row.setHost(req.host().trim());
        }
        if (req.port() != null) {
            if (req.port() < 1 || req.port() > 65535) throw ApiException.badRequest("Port must be between 1 and 65535.");
            row.setPort(req.port());
        }
        if (req.username() != null && !req.username().isBlank()) {
            row.setUsername(req.username().trim());
        }
        if (req.password() != null && !req.password().isBlank()) {
            if (!SmtpSettingsCrypto.keyUsable(jwtSecret)) {
                throw ApiException.badRequest(
                        "Cannot save the SMTP password on this server — no usable JWT secret is configured. "
                                + "Set JWT_SECRET to a real secret and restart the backend, then save the password again.");
            }
            row.setPasswordEncrypted(SmtpSettingsCrypto.encrypt(jwtSecret, req.password().trim()));
        }
        if (req.fromAddress() != null && !req.fromAddress().isBlank()) {
            row.setFromAddress(req.fromAddress().trim());
        }
        if (req.enabled() != null) {
            row.setEnabled(req.enabled());
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }
}
