package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for the Gmail SMTP sender used by the MSport
 * email-OTP verification flow (one row, fixed id — mirrors the
 * ReoonSettings / AlphaPaySettings pattern). The
 * 16-character Gmail app password is stored AES-256-GCM encrypted
 * (see SmtpSettingsCrypto). A missing row — or a blank username /
 * password — reads exactly as before: the Railway env values
 * (app.smtp.*) are the fallback. {@code enabled} is the master
 * switch: OTP verification runs only when it resolves true. It is
 * ON by default when credentials are present (see
 * SmtpSettingsService.resolved()), and the super admin can flip it
 * off in the panel — OFF means the whole system is dormant. MSport
 * only: no other skin sends OTP mail, so this setting changes
 * nothing for them.
 */
@Entity
@Table(name = "smtp_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class SmtpSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa");

    @Id
    private UUID id;

    /** SMTP host. Default smtp.gmail.com when blank. */
    @Column(name = "host")
    private String host;

    /** SMTP port. Default 587 when null. */
    @Column(name = "port")
    private Integer port;

    /** Gmail address the mail is sent from / authenticated as. */
    @Column(name = "username")
    private String username;

    /** Base64(iv + ciphertext) of the 16-character Gmail app password, AES-256-GCM. Null when never saved. */
    @Column(name = "password_encrypted", columnDefinition = "TEXT")
    private String passwordEncrypted;

    /** From address on the sent mail. Defaults to the username when blank. */
    @Column(name = "from_address")
    private String fromAddress;

    /** Master switch: OTP verification runs only when true. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
