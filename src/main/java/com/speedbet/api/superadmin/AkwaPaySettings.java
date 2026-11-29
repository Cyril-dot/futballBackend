package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for AkwaPay (ShinobiPay) — the Ghana Mobile
 * Money rail (one row, fixed id — mirrors the AlphaPaySettings /
 * SmtpSettings pattern). The secret key and the webhook secret are
 * stored AES-256-GCM encrypted (see AkwaPaySettingsCrypto); each has
 * its own column so they can be rotated independently. A missing row —
 * or a blank field — reads exactly as before: the Railway env values
 * (app.akwapay.*) are the fallback. The API base URL is not stored
 * here; it stays on its env default (https://akwapayapi.onrender.com/v1).
 */
@Entity
@Table(name = "akwapay_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class AkwaPaySettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the ShinobiPay secret key, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Base64(iv + ciphertext) of the ShinobiPay webhook secret (whsec_...), AES-256-GCM. Null when never saved. */
    @Column(name = "webhook_secret_encrypted", columnDefinition = "TEXT")
    private String webhookSecretEncrypted;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
