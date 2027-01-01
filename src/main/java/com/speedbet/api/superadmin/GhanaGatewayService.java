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
 * The single active Ghana deposit gateway: AkwaPay XOR Velora XOR
 * One Wallet XOR OpusTack Pay XOR FastPay XOR kevPay XOR PayTeller,
 * picked by the super
 * admin. Selecting
 * one blocks new deposits on the others (HTTP 409, code GATEWAY_INACTIVE) — the
 * customer page offers no gateway choice, it deposits through the
 * active rail only.
 *
 * Scope: this backend is shared with other skins, so the selection and
 * its enforcement apply to CrownBet (CrownBet origin, stamped
 * crown_bet account, or phone-only account — the same test Velora
 * deposits use), to 360 Soccer Betting origins (which read the
 * active gateway like CrownBet), and, for One Wallet, to the MSport
 * client
 * (X-Client: msport / MSport origin — CrownBet sends the same
 * X-Client header). MSport reads ONEWALLET while it is selected and
 * AKWAPAY otherwise, exactly as before One Wallet existed — Velora
 * OpusTack Pay and FastPay stay CrownBet-only, so MSport also
 * reads AKWAPAY
 * while either of them is selected; every other skin keeps AkwaPay
 * exactly as before and always reads AKWAPAY as its gateway. Nigeria
 * has no gateway-select mechanism here — the One Wallet master
 * switch is its selection (OneWalletService).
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
    public static final String ONEWALLET = "ONEWALLET";
    public static final String OPUSTACK = "OPUSTACK";
    public static final String FASTPAY = "FASTPAY";
    public static final String KEVPAY = "KEVPAY";
    public static final String PAYTELLER = "PAYTELLER";
    public static final String GATEWAY_INACTIVE = "GATEWAY_INACTIVE";

    private final GhanaGatewaySettingsRepository settings;
    private final AkwaPaySettingsService akwaPaySettings;
    private final VeloraSettingsService veloraSettings;
    private final OneWalletSettingsService oneWalletSettings;
    private final OpusTackSettingsService opustackSettings;
    private final FastPaySettingsService fastpaySettings;
    private final KevPaySettingsService kevpaySettings;
    private final PayTellerSettingsService paytellerSettings;

    // ─── Pure selection logic (unit-tested) ───────────────────────────────

    /** 'AKWAPAY'/'VELORA'/'ONEWALLET'/'OPUSTACK'/'FASTPAY'/'KEVPAY'/'PAYTELLER' (any case, trimmed), or null when not a valid gateway. */
    public static String normalise(String gateway) {
        if (gateway == null) return null;
        String g = gateway.trim().toUpperCase(Locale.ROOT);
        return (AKWAPAY.equals(g) || VELORA.equals(g) || ONEWALLET.equals(g)
                || OPUSTACK.equals(g) || FASTPAY.equals(g) || KEVPAY.equals(g)
                || PAYTELLER.equals(g)) ? g : null;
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

    /** One Wallet master switch. Never throws. */
    public boolean oneWalletEnabled() {
        return oneWalletSettings.enabled();
    }

    /** One Wallet ready = enabled flag on and a secret key resolves. Never throws. */
    public boolean oneWalletReady() {
        return oneWalletSettings.ready();
    }

    /** OpusTack Pay master switch. Never throws. */
    public boolean opustackEnabled() {
        return opustackSettings.enabled();
    }

    /** OpusTack Pay ready = enabled flag on and a secret resolves. Never throws. */
    public boolean opustackReady() {
        return opustackSettings.ready();
    }

    /** FastPay master switch. Never throws. */
    public boolean fastpayEnabled() {
        return fastpaySettings.enabled();
    }

    /** FastPay ready = enabled flag on and both secrets resolve. Never throws. */
    public boolean fastpayReady() {
        return fastpaySettings.ready();
    }

    /** kevPay master switch. Never throws. */
    public boolean kevpayEnabled() {
        return kevpaySettings.enabled();
    }

    /** kevPay ready = enabled flag on and the secret resolves. Never throws. */
    public boolean kevpayReady() {
        return kevpaySettings.ready();
    }

    /** PayTeller master switch. Never throws. */
    public boolean paytellerEnabled() {
        return paytellerSettings.enabled();
    }

    /** PayTeller ready = enabled flag on and apiKey+merchantId+username resolve. Never throws. */
    public boolean paytellerReady() {
        return paytellerSettings.ready();
    }

    private boolean ready(String gateway) {
        if (VELORA.equals(gateway)) return veloraReady();
        if (ONEWALLET.equals(gateway)) return oneWalletReady();
        if (OPUSTACK.equals(gateway)) return opustackReady();
        if (FASTPAY.equals(gateway)) return fastpayReady();
        if (KEVPAY.equals(gateway)) return kevpayReady();
        if (PAYTELLER.equals(gateway)) return paytellerReady();
        return akwapayReady();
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
                activeGateway(), akwapayReady(), veloraReady(), veloraEnabled(),
                oneWalletReady(), oneWalletEnabled(),
                opustackReady(), opustackEnabled(),
                fastpayReady(), fastpayEnabled(),
                kevpayReady(), kevpayEnabled(),
                paytellerReady(), paytellerEnabled());
    }

    /**
     * Customer view. CrownBet and 360 Soccer Betting read the active
     * gateway and whether it is ready. The MSport client reads
     * ONEWALLET while One Wallet is
     * the selected gateway and AKWAPAY otherwise (its behaviour before
     * One Wallet existed — Velora, OpusTack Pay and FastPay stay
     * CrownBet-only).
     * Every other
     * skin keeps AkwaPay as before.
     */
    public GhanaGatewayDtos.DepositGatewayResponse depositView(User user, HttpServletRequest request) {
        if (isCrownBet(user, request) || MsportOrigin.is360(request)) {
            String active = activeGateway();
            return new GhanaGatewayDtos.DepositGatewayResponse(active, ready(active));
        }
        if (MsportOrigin.isMsport(request) && ONEWALLET.equals(activeGateway())) {
            return new GhanaGatewayDtos.DepositGatewayResponse(ONEWALLET, oneWalletReady());
        }
        return new GhanaGatewayDtos.DepositGatewayResponse(AKWAPAY, akwapayReady());
    }

    /** Persist the super admin's pick. Only 'AKWAPAY', 'VELORA', 'ONEWALLET', 'OPUSTACK', 'FASTPAY', 'KEVPAY' or 'PAYTELLER' is accepted. */
    @Transactional
    public GhanaGatewayDtos.ActiveGatewayResponse updateActive(String gateway, String updatedBy) {
        String picked = normalise(gateway);
        if (picked == null) {
            throw ApiException.badRequest("Choose AKWAPAY, VELORA, ONEWALLET, OPUSTACK, FASTPAY, KEVPAY or PAYTELLER as the active Ghana deposit gateway.");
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
     * Block a new AkwaPay deposit while another gateway is active:
     * CrownBet whenever AkwaPay is not the pick, and the MSport client
     * while One Wallet is the pick (single-active means AkwaPay and
     * One Wallet never take new MSport deposits at the same time).
     * Other skins are never blocked.
     */
    public void requireAkwaPayActive(User user, HttpServletRequest request) {
        String active = activeGateway();
        boolean blocked = (isCrownBet(user, request) && !AKWAPAY.equals(active))
                || (MsportOrigin.isMsport(request) && ONEWALLET.equals(active));
        if (blocked) {
            throw new ApiException(
                    "AkwaPay deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new Velora deposit when Velora is not the active gateway. */
    public void requireVeloraActive() {
        if (!VELORA.equals(activeGateway())) {
            throw new ApiException(
                    "Velora deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new One Wallet Ghana deposit when One Wallet is not the active gateway. */
    public void requireOneWalletActive() {
        if (!ONEWALLET.equals(activeGateway())) {
            throw new ApiException(
                    "One Wallet deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new OpusTack Pay deposit when OpusTack Pay is not the active gateway. */
    public void requireOpusTackActive() {
        if (!OPUSTACK.equals(activeGateway())) {
            throw new ApiException(
                    "OpusTack Pay deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new FastPay deposit when FastPay is not the active gateway. */
    public void requireFastPayActive() {
        if (!FASTPAY.equals(activeGateway())) {
            throw new ApiException(
                    "FastPay deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new kevPay deposit when kevPay is not the active gateway. */
    public void requireKevPayActive() {
        if (!KEVPAY.equals(activeGateway())) {
            throw new ApiException(
                    "kevPay deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }

    /** Block a new PayTeller deposit when PayTeller is not the active gateway. */
    public void requirePayTellerActive() {
        if (!PAYTELLER.equals(activeGateway())) {
            throw new ApiException(
                    "Mobile money deposits are currently unavailable — please use the active deposit method.",
                    HttpStatus.CONFLICT, GATEWAY_INACTIVE);
        }
    }
}
