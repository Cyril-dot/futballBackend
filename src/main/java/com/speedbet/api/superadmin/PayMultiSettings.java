package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for PayMultiGateway (CrownBet Ghana MoMo rail —
 * one row, fixed id — mirrors the FlutterwaveSettings / AkwaPaySettings
 * pattern). The secret key (sk_test_... / sk_live_...) and the webhook
 * secret (whsec_...) are stored AES-256-GCM encrypted (see
 * PayMultiSettingsCrypto); each has its own column so they can be saved
 * and rotated independently. A missing row reads as: disabled, base URL
 * https://paymultigateway.com/api/v1, no secrets (env app.paymulti.* is
 * the fallback for each field). New table/columns arrive via Hibernate
 * ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "paymulti_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PayMultiSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("99999999-aaaa-bbbb-cccc-dddddddddddd");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the PayMulti secret key, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Base64(iv + ciphertext) of the PayMulti webhook secret, AES-256-GCM. Null when never saved. */
    @Column(name = "webhook_secret_encrypted", columnDefinition = "TEXT")
    private String webhookSecretEncrypted;

    /** Master switch for the rail. Null/false = deposits refused. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    /** API base URL override. Null/blank = https://paymultigateway.com/api/v1. */
    @Column(name = "base_url")
    private String baseUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
