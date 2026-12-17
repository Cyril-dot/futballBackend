package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;

/**
 * The single active Ghana deposit gateway for CrownBet: AkwaPay XOR
 * Velora, picked by the super admin. Selecting one blocks new deposits
 * on the other (HTTP 409, code GATEWAY_INACTIVE) — the customer page
 * offers no gateway choice, it deposits through the active rail only.
 *
 * Scope: this backend is shared with other skins, so the selection and
 * its enforcement apply to CrownBet only (CrownBet origin, stamped
 * crown_bet account, or phone-only account — the same test Velora
 * deposits use). Other skins keep AkwaPay exactly as before and always
 * read AKWAPAY as their gateway.
 *
 * Enforcement covers starting a deposit only. Status, OTP, callback
 * and webhook completion for in-flight payments are never blocked, so
 * a payment already made always credits even if the super admin
 * switches the active gateway mid-flight.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GhanaGatewayService {

    public static final String AKWAPAY = "AKWAPAY";
    public static final String VELORA = "VELORA";
    public static final String GATEWAY_INACTIVE = "GATEWAY_INACTIVE";

    private final GhanaGatewaySettingsRepository settings;
    private final AkwaPaySettingsService akwaPaySettings;
    private final VeloraSettingsService veloraSettings;

    // ─── Pure selection logic (unit-tested) ───────────────────────────────

    /** 'AKWAPAY'/'VELORA' (any case, trimmed), or null when not a valid gateway. */
    public static String normalise(String gateway) {
        if (gateway == null) return null;
        String g = gateway.trim().toUpperCase(Locale.ROOT);
        return (AKWAPAY.equals(g) || VELORA.equals(g)) ? g : null;
    }

    /**
     * Default when the super admin has never picked: AkwaPay when its
     * key resolves, else Velora when Velora is enabled, else AkwaPay.
     */
    public static String resolveDefault(boolean akwapayReady, boolean veloraEnabled) {
        if (akwapayReady) return AKWAPAY;
        if (veloraEnabled) return VELORA;
        return AKWAPAY;
    }

    /** Stored pick wins when valid; otherwise the resolved default. */
    public static String resolveActive(String stored, boolean akwapayReady, boolean veloraEnabled) {
        String picked = normalise(stored);
        return picked != null ? picked : resolveDefault(akwapayReady, veloraEnabled);
    }

    /** CrownBet scope: CrownBet origin, stamped account, or phone-only account. */
    public static boolean isCrownBet(User user, HttpServletRequest request) {
        if (MsportOrigin.isCrownBet(request)) return true;
        return user != null && (user.isCrownBet() || user.getEmail() == null);
    }

    // ─── Readiness ────────────────────────────────────────────────────────

    /** AkwaPay ready = a secret key resolves (stored or env). Never throws. */
    public boolean akwapayReady() {
        return akwaPaySettings.configured();
    }

    /** Velora master switch. Never throws. */
    public boolean veloraEnabled() {
        VeloraSettingsService.Resolved cfg = veloraSettings.resolvedOrNull();
        return cfg != null && cfg.enabled();
    }

    /** Velora ready = enabled flag on and a secret resolves. Never throws. */
    public boolean veloraReady() {
        VeloraSettingsService.Resolved cfg = veloraSettings.resolvedOrNull();
        return cfg != null && cfg.enabled()
                && cfg.secretKey() != null && !cfg.secretKey().isBlank();
    }

    private boolean ready(String gateway) {
        return VELORA.equals(gateway) ? veloraReady() : akwapayReady();
    }

    // ─── Active selection ─────────────────────────────────────────────────

    /** The active gateway for CrownBet. Never throws — an unreadable row reads as the default. */
    public String activeGateway() {
        String stored = null;
        try {
            stored = settings.findById(GhanaGatewaySettings.SINGLETON_ID)
                    .map(GhanaGatewaySettings::getActiveGateway)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("ghana gateway: settings unreadable — using default: {}", e.getMessage());
        }
        return resolveActive(stored, akwapayReady(), veloraEnabled());
    }

    /** Super-admin view: active gateway plus each rail's readiness. */
    public GhanaGatewayDtos.ActiveGatewayResponse activeView() {
        return new GhanaGatewayDtos.ActiveGatewayResponse(
                activeGateway(), akwapayReady(), veloraReady(), veloraEnabled());
    }

    /**
     * Customer view. CrownBet reads the active gateway and whether it
     * is ready; every other skin keeps AkwaPay as before.
     */
    public GhanaGatewayDtos.DepositGatewayResponse depositView(User user, HttpServletRequest request) {
        if (!isCrownBet(user, request)) {
            return new GhanaGatewayDtos.DepositGatewayResponse(AKWAPAY, akwapayReady());
        }
        String active = activeGateway();
        return new GhanaGatewayDtos.DepositGatewayResponse(active, ready(active));
    }

    /** Persist the super admin's pick. Only 'AKWAPAY' or 'VELORA' is accepted. */
    @Transactional
    public GhanaGatewayDtos.ActiveGatewayResponse updateActive(String gateway, String updatedBy) {
        String picked = normalise(gateway);
        if (picked == null) {
            throw ApiException.badRequest("Choose AKWAPAY or VELORA as the active Ghana deposit gateway.");
        }
        GhanaGatewaySettings row = settings.findById(GhanaGatewaySettings.SINGLETON_ID)
                .orElseGet(() -> GhanaGatewaySettings.builder()
                        .id(GhanaGatewaySettings.SINGLETON_ID).build());
        row.setActiveGateway(picked);
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        log.info("ghana gateway: active gateway set to {} by {}", picked, updatedBy);
        return activeView();
    }

    // ─── Enforcement (starting a deposit only) ────────────────────────────

    /**
     * Block a new CrownBet AkwaPay deposit when Velora is the active
     * gateway. Other skins are never blocked.
     */
    public void requireAkwaPayActive(User user, HttpServletRequest request) {
        if (isCrownBet(user, request) && VELORA.equals(activeGateway())) {
            throw new ApiException(
                    "AkwaPay deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new Velora deposit when AkwaPay is the active gateway. */
    public void requireVeloraActive() {
        if (AKWAPAY.equals(activeGateway())) {
            throw new ApiException(
                    "Velora deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }
}
