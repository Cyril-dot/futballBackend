package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for FastPay direct MoMo push (CrownBet
 * Ghana rail — one row, fixed id — mirrors the OpusTackSettings
 * pattern). The sk_ API secret and the separate webhook signing
 * secret are each stored AES-256-GCM encrypted (see
 * FastPaySettingsCrypto). A missing row reads as: disabled, base
 * URL https://fastpay-neon.vercel.app, no secrets (env
 * FASTPAY_SECRET_KEY / FASTPAY_WEBHOOK_SECRET are the fallbacks).
 * New table arrives via Hibernate ddl-auto=update on boot — no
 * manual SQL.
 */
@Entity
@Table(name = "fastpay_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class FastPaySettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("99999999-aaaa-bbbb-cccc-dddddddddddd");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the FastPay sk_ secret, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Base64(iv + ciphertext) of the webhook signing secret, AES-256-GCM. Null when never saved. */
    @Column(name = "webhook_secret_encrypted", columnDefinition = "TEXT")
    private String webhookSecretEncrypted;

    /** Master switch for the rail. Null/false = new deposits refused. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    /** API base URL override. Null/blank = https://fastpay-neon.vercel.app. */
    @Column(name = "base_url")
    private String baseUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
