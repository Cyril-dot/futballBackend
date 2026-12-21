package com.speedbet.api.superadmin;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Singleton row holding the ONE active Ghana deposit gateway for
 * MSport: 'AKWAPAY' (ShinobiPay direct MoMo push) or 'PAYGATE'
 * (hosted online checkout), never both. The super admin picks it in
 * the gateway panel; the customer deposit wizard shows only the
 * active rail's method. A missing row reads as AKWAPAY — today's
 * behaviour, unchanged until the super admin switches (saving PayGate
 * keys never auto-switches). This is MSport's own table, separate
 * from CrownBet's ghana_gateway_settings. New table arrives via
 * Hibernate ddl-auto=update on boot — no manual SQL.
 */
@Entity
@Table(name = "msport_gateway_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class MsportGatewaySettings {

    /** The one and only row's id. */
    public static final UUID SINGLETON_ID = UUID.fromString("bbbbbbbb-cccc-dddd-eeee-ffffffffffff");

    @Id
    private UUID id;

    /** 'AKWAPAY' or 'PAYGATE' — the single active Ghana deposit gateway. */
    @Column(name = "active_gateway")
    private String activeGateway;

    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Email of the super admin who last changed the active gateway. */
    @Column(name = "updated_by")
    private String updatedBy;
}
