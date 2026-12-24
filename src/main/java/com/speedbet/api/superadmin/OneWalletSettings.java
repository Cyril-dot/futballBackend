package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton settings row for One Wallet (onenwallet.com) — the MSport
 * Ghana MoMo / Nigeria bank+card deposit rail (one row, fixed id —
 * mirrors the VeloraSettings / AkwaPaySettings pattern). The secret key
 * (ok_test_... / ok_live_...) is stored AES-256-GCM encrypted (see
 * OneWalletSettingsCrypto) and is set ONLY from the super-admin panel —
 * never env-compulsory, never returned in full, never logged. There is
 * no webhook secret to store: One Wallet signs deliveries with its
 * Ed25519 private key and this backend verifies against the published
 * public keys. New table arrives via Hibernate ddl-auto=update on
 * boot — no manual SQL.
 */
@Entity
@Table(name = "onewallet_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class OneWalletSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Id
    private UUID id;

    /** Base64(iv + ciphertext) of the One Wallet secret key, AES-256-GCM. Null when never saved. */
    @Column(name = "secret_key_encrypted", columnDefinition = "TEXT")
    private String secretKeyEncrypted;

    /**
     * Master switch for the rail. Null/false = One Wallet deposits
     * refused. Default false — the rail ships OFF; the super admin
     * saves the key, enables it, and (for Ghana) selects ONEWALLET as
     * the single active Ghana gateway. Nigeria has no gateway-select
     * mechanism on this backend, so this switch is also the Nigeria
     * selection.
     */
    @Column(name = "enabled")
    private Boolean enabled;

    /** Nigeria selection: true = One Wallet runs NG deposits, false/null = Flutterwave. */
    @Column(name = "nigeria_selected")
    private Boolean nigeriaSelected;

    /** API base URL override. Null/blank = https://www.onenwallet.com/v1. */
    @Column(name = "base_url")
    private String baseUrl;

    /** Webhook URL registered with One Wallet. Null/blank = derived default. */
    @Column(name = "webhook_url", columnDefinition = "TEXT")
    private String webhookUrl;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last saved the settings. */
    @Column(name = "updated_by")
    private String updatedBy;
}
