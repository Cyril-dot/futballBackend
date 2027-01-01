package com.speedbet.api.common;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.util.Set;

/**
 * MSport-origin detection for MSport-only behaviour on the shared
 * backend. A request is MSport-origin when it carries the
 * {@code X-Client: msport} header (sent by the MSport frontend) or when
 * its Origin/Referer host is megasportst.com (with or without www).
 * Every other skin never matches, so MSport-only checks built on this
 * leave the other skins' behaviour exactly as it is today.
 */
public final class MsportOrigin {

    private MsportOrigin() {
    }

    /**
     * CrownBet origin: the CrownBet frontend sends {@code X-Client:
     * msport} like MSport, so isMsport() matches it too — this exact
     * Origin check is what separates CrownBet-only behaviour (compulsory
     * referral, phone-only accounts, no email verification) from MSport
     * proper. If CrownBet moves domain, add the new origin here and to
     * SecurityConfig's CORS allowlist together.
     */
    /** Every origin CrownBet is served from. Keep in sync with
     *  SecurityConfig's CORS allowlist. */
    public static final Set<String> CROWNBET_ORIGINS = Set.of(
            "https://www.crownnbet.site",
            "https://crownnbet.site",
            "https://mega-lyart-six.vercel.app");

    public static boolean isCrownBet(HttpServletRequest req) {
        if (req == null) return false;
        String origin = req.getHeader("Origin");
        return origin != null
                && CROWNBET_ORIGINS.contains(origin.trim().toLowerCase());
    }

    /** Every origin 360 Soccer Betting is served from. Keep in sync with
     *  SecurityConfig's CORS allowlist. */
    public static final Set<String> ORIGINS_360 = Set.of(
            "https://www.360soccerbetting.win",
            "https://360soccerbetting.win",
            "https://360bett.vercel.app");

    /** 360 Soccer Betting origin (exact Origin match, like CrownBet). */
    public static boolean is360(HttpServletRequest req) {
        if (req == null) return false;
        String origin = req.getHeader("Origin");
        return origin != null
                && ORIGINS_360.contains(origin.trim().toLowerCase());
    }

    /**
     * The CrownBet origin this request came from (Origin, else Referer),
     * or {@code fallback} when neither names a CrownBet origin — used to
     * send browsers back to the CrownBet domain they started on.
     */
    public static String crownBetOriginOrDefault(HttpServletRequest req, String fallback) {
        if (req == null) return fallback;
        for (String header : new String[] {"Origin", "Referer"}) {
            String value = req.getHeader(header);
            if (value == null || value.isBlank()) continue;
            try {
                URI uri = new URI(value.trim());
                if (uri.getScheme() == null || uri.getHost() == null) continue;
                String origin = uri.getScheme().toLowerCase() + "://"
                        + uri.getHost().toLowerCase()
                        + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
                if (CROWNBET_ORIGINS.contains(origin)) return origin;
            } catch (Exception ignored) {
                // fall through to the default origin
            }
        }
        return fallback;
    }

    public static boolean isMsport(HttpServletRequest req) {
        if (req == null) return false;
        String client = req.getHeader("X-Client");
        if (client != null && "msport".equalsIgnoreCase(client.trim())) return true;
        return isMsportHost(req.getHeader("Origin")) || isMsportHost(req.getHeader("Referer"));
    }

    private static boolean isMsportHost(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            String host = new URI(url).getHost();
            return host != null
                    && ("megasportst.com".equalsIgnoreCase(host)
                            || "www.megasportst.com".equalsIgnoreCase(host));
        } catch (Exception e) {
            return false;
        }
    }
}
