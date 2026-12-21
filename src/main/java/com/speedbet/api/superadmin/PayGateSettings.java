package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for PayGate — the Ghana Mobile Money hosted
 * checkout rail (one row, fixed id — mirrors the AkwaPaySettings /
 * FlutterwaveSettings pattern). The secret key, the webhook secret and
 * the webhook URL token are stored AES-256-GCM encrypted (see
 * PayGateSettingsCrypto); each has its own column so they can be
 * rotated independently. A missing row — or a blank field — reads
 * exactly as before: the env values (app.paygate.*) are the fallback.
 * The API base URL is not stored here; it stays on its env default
 * (PAYGATE_BASE_URL — the documented host is a placeholder domain, so
 * the real one may move without a code change).
 *
 * The webhook token is generated once at runtime (never hardcoded)
 * and rides in the webhook URL as a query param: PayGate's webhook
 * payload and signature scheme are undocumented, so the token in the
 * registered URL is what proves a webhook call really came from
 * PayGate until a live payment proves the real shape.
 */
@Entity
@Table(name = "paygate_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PayGateSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("99999999-aaaa-bbbb-cccc-dddddddddddd");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the PayGate secret key (sk_live_...), AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Base64(iv + ciphertext) of the PayGate webhook secret, AES-256-GCM. Null when never saved. */
    @Column(name = "webhook_secret_encrypted", columnDefinition = "TEXT")
    private String webhookSecretEncrypted;

    /**
     * Base64(iv + ciphertext) of the random webhook URL token,
     * AES-256-GCM. Generated once by PayGateSettingsService the first
     * time the webhook URL is read; null until then.
     */
    @Column(name = "webhook_token_encrypted", columnDefinition = "TEXT")
    private String webhookTokenEncrypted;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
