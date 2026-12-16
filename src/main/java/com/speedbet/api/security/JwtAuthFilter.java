package com.speedbet.api.security;

import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.user.EmailOtpService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final UserDetailsService userDetailsService;
    private final EmailOtpService emailOtpService;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest req,
                                    @NonNull HttpServletResponse res,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        var authHeader = req.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            chain.doFilter(req, res);
            return;
        }

        var token = authHeader.substring(7);
        String username;

        try {
            username = jwtService.extractUsername(token);
        } catch (ExpiredJwtException e) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\": \"Token expired, please log in again\"}");
            return;
        } catch (JwtException e) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\": \"Invalid token\"}");
            return;
        }

        if (username != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            var userDetails = userDetailsService.loadUserByUsername(username);
            if (jwtService.isValid(token, userDetails)) {
                // The whole verification system is dormant when OTP
                // verification is off (SMTP switch off or no credentials):
                // flagged, blocked and unverified accounts are not
                // enforced at all — they use the site as normal, and
                // enforcement resumes the moment the switch goes back on.
                // configured() never throws, but any failure reading the
                // setting fails OPEN (dormant) — it must never 500 a request.
                boolean verificationOn;
                try {
                    verificationOn = emailOtpService.configured();
                } catch (Exception e) {
                    verificationOn = false;
                }
                // MSport only: a player account flagged with a fake email is
                // logged out — every authenticated call from MSport answers
                // 401 EMAIL_INVALID and the refresh cookie is cleared, so
                // the frontend shows the update-email popup. Skipped for
                // /api/auth/** (login / refresh / the recovery endpoints
                // must stay reachable) and for staff (an admin must never
                // be locked out of the panel by a flag). Other skins never
                // match the MSport-origin check, so they pass through
                // untouched. Skipped entirely while verification is off.
                if (verificationOn
                        && userDetails instanceof User user
                        && user.isEmailInvalid()
                        && user.getRole() == UserRole.USER
                        && !req.getRequestURI().startsWith("/api/auth/")
                        && MsportOrigin.isMsport(req)
                        && !MsportOrigin.isCrownBet(req)) {
                    // Clear with the same SameSite=None; Secure attributes
                    // the cookie was set with, or the browser ignores it.
                    res.addHeader("Set-Cookie", ResponseCookie.from("refreshToken", "")
                            .httpOnly(true).secure(true).sameSite("None").path("/api/auth/refresh").maxAge(0).build().toString());
                    res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    res.setContentType("application/json");
                    // The 24h change-or-ban notice: the account's verification
                    // deadline (set when manual verification proved the mail
                    // fake) rides along so the update-email popup can show
                    // the warning. Omitted when there is no deadline; any
                    // failure reading it fails open (no deadline) — it must
                    // never 500 the request. LocalDateTime text contains no
                    // quote or backslash, so it is JSON-safe as-is.
                    String deadlineJson = "";
                    try {
                        var dueAt = user.getEmailVerificationDueAt();
                        if (dueAt != null) deadlineJson = ",\"deadline\":\"" + dueAt.toString() + "\"";
                    } catch (Exception ignored) {
                        // No deadline — the popup shows without the warning.
                    }
                    res.getWriter().write("{\"success\":false,\"message\":\"Your email address is invalid. Please update it to a valid email address.\",\"code\":\"EMAIL_INVALID\"" + deadlineJson + "}");
                    return;
                }
                // MSport only: a BLOCKED account (24h verification deadline
                // passed) is logged out — every authenticated call from
                // MSport answers 403 ACCOUNT_BLOCKED and the refresh cookie
                // is cleared, so the frontend drops the session. Skipped
                // for /api/auth/** (login must stay reachable to report
                // the block) and for staff. Other skins never match.
                // Skipped entirely while verification is off.
                if (verificationOn
                        && userDetails instanceof User user
                        && user.isAccountBlocked()
                        && user.getRole() == UserRole.USER
                        && !req.getRequestURI().startsWith("/api/auth/")
                        && MsportOrigin.isMsport(req)
                        && !MsportOrigin.isCrownBet(req)) {
                    // Clear with the same SameSite=None; Secure attributes
                    // the cookie was set with, or the browser ignores it.
                    res.addHeader("Set-Cookie", ResponseCookie.from("refreshToken", "")
                            .httpOnly(true).secure(true).sameSite("None").path("/api/auth/refresh").maxAge(0).build().toString());
                    res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    res.setContentType("application/json");
                    res.getWriter().write("{\"success\":false,\"message\":\"Your account is blocked because your email was not verified within 24 hours. Verify your email to restore access.\",\"code\":\"ACCOUNT_BLOCKED\"}");
                    return;
                }
                // MSport only: an UNVERIFIED player may not move money —
                // deposit inits, bet placement and withdrawals answer 403
                // EMAIL_NOT_VERIFIED. Reads, cashouts, OTP/verify
                // continuations and webhooks pass through (they finish
                // money already in flight). Flagged accounts already got
                // 401 EMAIL_INVALID above; blocked accounts got 403
                // ACCOUNT_BLOCKED. Staff are exempt; other skins never
                // match the MSport-origin check. Skipped entirely while
                // verification is off — unverified players can deposit,
                // bet and withdraw while off.
                if (verificationOn
                        && userDetails instanceof User user
                        && !user.isEmailVerified()
                        && !user.isEmailInvalid()
                        && user.getRole() == UserRole.USER
                        && MsportOrigin.isMsport(req)
                        && !MsportOrigin.isCrownBet(req)
                        && isMoneyInitiating(req)) {
                    res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    res.setContentType("application/json");
                    res.getWriter().write("{\"success\":false,\"message\":\"Verify your email to deposit, place bets or withdraw.\",\"code\":\"EMAIL_NOT_VERIFIED\"}");
                    return;
                }
                var auth = new UsernamePasswordAuthenticationToken(
                        userDetails, null, userDetails.getAuthorities());
                auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(req));
                SecurityContextHolder.getContext().setAuthentication(auth);
            } else {
                // Diagnostic: a Bearer token arrived but did not authenticate.
                // Without this line the request silently reaches the entry
                // point as anonymous and answers an empty 401, which the
                // frontend reads as "session expired" — see the 2026-11-30
                // /admin/matches/auto logout. Log the cause, never the token.
                boolean expired;
                try { expired = jwtService.isExpired(token); } catch (Exception e) { expired = true; }
                log.warn("JWT not valid: uri={} method={} subject={} expired={}",
                        req.getRequestURI(), req.getMethod(), username, expired);
            }
        }
        chain.doFilter(req, res);
    }

    /**
     * True when this POST starts a money movement — the only calls an
     * unverified MSport player is blocked from. Deposit inits on every
     * gateway (all end in /init, plus the AkwaPay hosted /checkout and
     * the Stripe /intent), player-submitted manual deposits, both
     * withdrawal endpoints, sportsbook bet placement and casino stakes
     * (/play, /start). Deliberately NOT matched: continuations that
     * finish money already in flight (verify / otp / submit-otp /
     * submit-birthday, cashouts, mines reveal, football settle),
     * webhooks (unauthenticated — this filter never sees them), and
     * /api/user/upgrade-to-admin/{id}/init (an admin purchase, not a
     * deposit, bet or withdrawal).
     */
    private static boolean isMoneyInitiating(HttpServletRequest req) {
        if (!"POST".equalsIgnoreCase(req.getMethod())) return false;
        String uri = req.getRequestURI();
        if (uri.startsWith("/api/wallet/deposit/")
                && (uri.contains("/init") || uri.endsWith("/checkout") || uri.endsWith("/intent"))) return true;
        if (uri.equals("/api/wallet/simple-deposits")
                || uri.equals("/api/wallet/bank-deposits")
                || uri.equals("/api/wallet/binance-deposits")) return true;
        if (uri.equals("/api/wallet/withdrawals") || uri.equals("/api/wallet/withdraw")) return true;
        if (uri.equals("/api/bets")) return true;
        if (uri.startsWith("/api/games/") && (uri.endsWith("/play") || uri.endsWith("/start"))) return true;
        return false;
    }
}