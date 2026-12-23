package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton row holding the super admin's deposits-paused switch
 * (owner order 2026-12-23: an option to pause deposits in general).
 * A missing row reads as deposits OPEN — every deployment sharing
 * this code keeps taking deposits exactly as before until its own
 * super admin pauses them. Pausing blocks STARTING a deposit only;
 * status, OTP, webhook and admin-approve completion for money
 * already in flight is never blocked. New table arrives via
 * Hibernate ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "deposit_pause_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class DepositPauseSettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("eeeeeeee-ffff-0000-1111-222222222222");

    @Id
    private UUID id;

    /** True while deposits are paused. Null (older row) reads as open. */
    @Column(name = "deposits_paused")
    private Boolean depositsPaused;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last flipped the switch. */
    @Column(name = "updated_by")
    private String updatedBy;
}
