package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for Flutterwave (the Nigeria Naira rail — one
 * row, fixed id — mirrors the AkwaPaySettings pattern). The v3 secret key
 * and the webhook secret hash (the "Secret Hash" set under Settings >
 * Webhooks in the Flutterwave dashboard) are stored AES-256-GCM
 * encrypted (see FlutterwaveSettingsCrypto); each has its own column so
 * they can be rotated independently. A missing row — or a blank field —
 * reads exactly as before: the env values (app.flutterwave.*) are the
 * fallback. The API base URL is not stored here; it stays on its env
 * default (https://api.flutterwave.com/v3).
 */
@Entity
@Table(name = "flutterwave_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class FlutterwaveSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("88888888-9999-aaaa-bbbb-cccccccccccc");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the Flutterwave v3 secret key (FLWSECK_...), AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Base64(iv + ciphertext) of the Flutterwave webhook secret hash, AES-256-GCM. Null when never saved. */
    @Column(name = "webhook_hash_encrypted", columnDefinition = "TEXT")
    private String webhookHashEncrypted;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
