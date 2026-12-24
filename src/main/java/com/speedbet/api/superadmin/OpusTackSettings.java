package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for OpusTack Pay direct MoMo push (CrownBet
 * Ghana rail — one row, fixed id — mirrors the VeloraSettings pattern).
 * The merchant secret is stored AES-256-GCM encrypted (see
 * OpusTackSettingsCrypto). A missing row reads as: disabled, base URL
 * https://opustack-pay-production.up.railway.app, no secret (env
 * OPUSTACK_SECRET_KEY is the fallback). New table arrives via
 * Hibernate ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "opustack_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class OpusTackSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("dddddddd-eeee-ffff-0000-111111111111");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the OpusTack Pay secret, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Master switch for the rail. Null/false = new deposits refused. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    /** API base URL override. Null/blank = https://opustack-pay-production.up.railway.app. */
    @Column(name = "base_url")
    private String baseUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
