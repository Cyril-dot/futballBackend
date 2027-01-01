package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for PayTeller direct MoMo (Ghana rail — one
 * row, fixed id — mirrors the KevPaySettings pattern). The API key,
 * merchant id, username and webhook signing secret are each stored
 * AES-256-GCM encrypted (see PayTellerSettingsCrypto). A missing row
 * reads as: disabled, base URL https://paytelller.com/api/v1, no
 * credentials (env PAYTELLER_API_KEY / PAYTELLER_MERCHANT_ID /
 * PAYTELLER_USERNAME / PAYTELLER_WEBHOOK_SECRET are the fallbacks).
 * New table arrives via Hibernate ddl-auto=update on boot — no
 * manual SQL.
 */
@Entity
@Table(name = "payteller_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PayTellerSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("77777777-aaaa-bbbb-cccc-dddddddddddd");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the API key, AES-256-GCM. Null when never saved. */
    @Column(name = "api_key_encrypted", columnDefinition = "TEXT")
    private String apiKeyEncrypted;

    /** Base64(iv + ciphertext) of the merchant id (TTM-xxxxxxxx), AES-256-GCM. */
    @Column(name = "merchant_id_encrypted", columnDefinition = "TEXT")
    private String merchantIdEncrypted;

    /** Base64(iv + ciphertext) of the merchant username, AES-256-GCM. */
    @Column(name = "username_encrypted", columnDefinition = "TEXT")
    private String usernameEncrypted;

    /** Base64(iv + ciphertext) of the webhook signing secret, AES-256-GCM. */
    @Column(name = "webhook_secret_encrypted", columnDefinition = "TEXT")
    private String webhookSecretEncrypted;

    /** Master switch for the rail. Null/false = new deposits refused. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    /** API base URL override. Null/blank = https://paytelller.com/api/v1. */
    @Column(name = "base_url")
    private String baseUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
