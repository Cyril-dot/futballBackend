package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.MsportOrigin;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;

/**
 * The single active Ghana deposit gateway for MSport: AkwaPay
 * (ShinobiPay direct MoMo push) XOR PayGate (hosted online checkout),
 * picked by the super admin. Selecting one blocks new deposits on
 * the other (HTTP 409, code GATEWAY_INACTIVE) — the customer wizard
 * offers only the active rail's method. MSport's mirror of CrownBet's
 * GhanaGatewayService, in its own table; CrownBet's selection and
 * enforcement are untouched.
 *
 * Scope: this backend is shared with other skins, so the selection
 * and its AkwaPay enforcement apply to MSport-origin requests only.
 * CrownBet's frontend also sends X-Client: msport, so MSport scope
 * is isMsport AND NOT isCrownBet — CrownBet keeps its own
 * AkwaPay/Velora rule and is never caught by this one. PayGate is
 * MSport-only by construction (only the MSport wizard calls it), so
 * its enforcement needs no scope check, exactly like Velora's.
 *
 * Default when the super admin has never picked: AKWAPAY — today's
 * behaviour, unchanged until the super admin switches. Saving
 * PayGate keys never auto-switches, and switching to PAYGATE is
 * refused while no PayGate secret key resolves, so the site is
 * never left with a dead active gateway.
 *
 * Enforcement covers starting a deposit only. Status, OTP, webhook
 * and admin-confirm completion for in-flight payments are never
 * blocked, so a payment already made always credits even if the
 * super admin switches the active gateway mid-flight.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MsportGatewayService {

    public static final String AKWAPAY = "AKWAPAY";
    public static final String PAYGATE = "PAYGATE";
    public static final String GATEWAY_INACTIVE = "GATEWAY_INACTIVE";

    /** Player-facing refusal — names no gateway. */
    private static final String INACTIVE_MESSAGE =
            "This deposit method is currently unavailable — please use the active deposit method.";

    private final MsportGatewaySettingsRepository settings;
    private final AkwaPaySettingsService akwaPaySettings;
    private final PayGateSettingsService payGateSettings;

    // ─── Pure selection logic (unit-tested) ───────────────────────────────

    /** 'AKWAPAY'/'PAYGATE' (any case, trimmed), or null when not a valid gateway. */
    public static String normalise(String gateway) {
        if (gateway == null) return null;
        String g = gateway.trim().toUpperCase(Locale.ROOT);
        return (AKWAPAY.equals(g) || PAYGATE.equals(g)) ? g : null;
    }

    /** Stored pick wins when valid; otherwise AKWAPAY, today's behaviour. */
    public static String resolveActive(String stored) {
        String picked = normalise(stored);
        return picked != null ? picked : AKWAPAY;
    }

    /**
     * MSport scope: MSport origin and NOT CrownBet origin (CrownBet's
     * frontend sends X-Client: msport too, so the CrownBet exclusion
     * is what keeps this rule off CrownBet).
     */
    public static boolean isMsport(HttpServletRequest request) {
        return MsportOrigin.isMsport(request) && !MsportOrigin.isCrownBet(request);
    }

    // ─── Readiness ────────────────────────────────────────────────────────

    /** AkwaPay ready = a secret key resolves (stored or env). Never throws. */
    public boolean akwapayReady() {
        return akwaPaySettings.configured();
    }

    /** PayGate ready = a secret key resolves (stored or env). Never throws. */
    public boolean paygateReady() {
        return payGateSettings.configured();
    }

    // ─── Active selection ─────────────────────────────────────────────────

    /** The active gateway for MSport. Never throws — an unreadable row reads as AKWAPAY. */
    public String activeGateway() {
        String stored = null;
        try {
            stored = settings.findById(MsportGatewaySettings.SINGLETON_ID)
                    .map(MsportGatewaySettings::getActiveGateway)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("msport gateway: settings unreadable — using default: {}", e.getMessage());
        }
        return resolveActive(stored);
    }

    /** Super-admin view: active gateway plus each rail's readiness. */
    public MsportGatewayDtos.ActiveGatewayResponse activeView() {
        return new MsportGatewayDtos.ActiveGatewayResponse(
                activeGateway(), akwapayReady(), paygateReady());
    }

    /**
     * Persist the super admin's pick. Only 'AKWAPAY' or 'PAYGATE' is
     * accepted. Switching to PAYGATE is refused while no PayGate
     * secret key resolves; switching to AKWAPAY is always allowed.
     */
    @Transactional
    public MsportGatewayDtos.ActiveGatewayResponse updateActive(String gateway, String updatedBy) {
        String picked = normalise(gateway);
        if (picked == null) {
            throw ApiException.badRequest("Choose AKWAPAY or PAYGATE as the active Ghana deposit gateway.");
        }
        if (PAYGATE.equals(picked) && !paygateReady()) {
            throw ApiException.badRequest("PAYGATE_NOT_CONFIGURED",
                    "Save the PayGate secret key first — the active gateway cannot switch "
                            + "to PayGate while no key is configured.");
        }
        MsportGatewaySettings row = settings.findById(MsportGatewaySettings.SINGLETON_ID)
                .orElseGet(() -> MsportGatewaySettings.builder()
                        .id(MsportGatewaySettings.SINGLETON_ID).build());
        row.setActiveGateway(picked);
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        log.info("msport gateway: active gateway set to {} by {}", picked, updatedBy);
        return activeView();
    }

    // ─── Enforcement (starting a deposit only) ────────────────────────────

    /**
     * Block a new MSport AkwaPay deposit when PayGate is the active
     * gateway. CrownBet and every other skin are never blocked.
     */
    public void requireAkwaPayActive(HttpServletRequest request) {
        if (isMsport(request) && PAYGATE.equals(activeGateway())) {
            throw new ApiException(INACTIVE_MESSAGE, HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new PayGate deposit when AkwaPay is the active gateway. */
    public void requirePayGateActive() {
        if (AKWAPAY.equals(activeGateway())) {
            throw new ApiException(INACTIVE_MESSAGE, HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }
}
