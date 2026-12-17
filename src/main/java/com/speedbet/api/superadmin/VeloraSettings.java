package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for Velora hosted OTP checkout (CrownBet Ghana
 * MoMo rail — one row, fixed id — mirrors the AkwaPaySettings pattern).
 * The merchant secret is stored AES-256-GCM encrypted (see
 * VeloraSettingsCrypto); the approved domain is the domain Velora has
 * whitelisted for this merchant and is sent on every initialize call.
 * A missing row reads as: disabled, base URL
 * https://elsemat.marketpaygh.online/api, no secret/domain (env
 * POTPAY_SECRET_KEY / VELORA_APPROVED_DOMAIN are the fallbacks). New
 * table arrives via Hibernate ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "velora_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class VeloraSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the Velora merchant secret, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /** Domain approved by Velora for this merchant (bare host, e.g. mega-lyart-six.vercel.app). */
    @Column(name = "approved_domain")
    private String approvedDomain;

    /** Master switch for the rail. Null/false = deposits refused. Default false. */
    @Column(name = "enabled")
    private Boolean enabled;

    /** API base URL override. Null/blank = https://elsemat.marketpaygh.online/api. */
    @Column(name = "base_url")
    private String baseUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
