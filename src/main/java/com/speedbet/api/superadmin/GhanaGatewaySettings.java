package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton row holding the ONE active Ghana deposit gateway for
 * CrownBet: 'AKWAPAY', 'VELORA', 'ONEWALLET', 'OPUSTACK' or
 * 'FASTPAY', never
 * more than one. The super admin picks it
 * in the gateway panel; the customer deposit page shows no gateway
 * choice and simply deposits through whichever rail is active here.
 * A missing row reads as the resolved default (see
 * GhanaGatewayService). New table arrives via Hibernate
 * ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "ghana_gateway_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class GhanaGatewaySettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("cccccccc-dddd-eeee-ffff-000000000000");

    @Id
    private UUID id;

    /** 'AKWAPAY'/'VELORA'/'ONEWALLET'/'OPUSTACK'/'FASTPAY' — the single active Ghana deposit gateway. */
    @Column(name = "active_gateway")
    private String activeGateway;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last changed the active gateway. */
    @Column(name = "updated_by")
    private String updatedBy;
}
