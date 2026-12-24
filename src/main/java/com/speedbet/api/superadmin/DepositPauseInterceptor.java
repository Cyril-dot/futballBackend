package com.speedbet.api.superadmin;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Set;

/**
 * Central enforcement of the deposits-paused switch: while paused,
 * STARTING a deposit is refused 409 DEPOSITS_PAUSED on every rail,
 * in one place, so no deposit-start endpoint can be missed.
 *
 * A deposit start is a POST that creates a new deposit:
 *   - any /api/wallet/deposit/** init endpoint (every gateway rail:
 *     direct push, hosted checkout, bank transfer, USSD, card, OPay)
 *   - the AkwaPay verify-first check (part of starting that deposit)
 *   - the One Wallet init + verify-number check on its contract paths
 *     (its /api/wallet/deposit/onewallet/init alias is covered by the
 *     /init rule below)
 *   - the Velora and Stripe deposit creates (no /init suffix)
 *   - manual proof submissions (USDT/Binance, bank, simple)
 * Everything else passes untouched — status polls, OTP submit,
 * verify/complete calls, webhooks, callbacks and admin approve of
 * already-started deposits — so money already in flight always
 * credits. Withdrawals and bets never pass through here.
 */
@Component
@RequiredArgsConstructor
public class DepositPauseInterceptor implements HandlerInterceptor {

    private final DepositPauseService depositPause;

    /** Deposit creates whose path carries no /init segment. */
    private static final Set<String> EXACT_STARTS = Set.of(
            "/api/deposits/onewallet/init",
            "/api/deposits/onewallet/verify-number",
            "/api/wallet/deposit/onewallet/verify-number",
            "/api/wallet/deposit/akwapay/verify",
            "/api/wallet/deposit/velora",
            "/api/wallet/deposit/stripe/intent",
            "/api/wallet/binance-deposits",
            "/api/wallet/bank-deposits",
            "/api/wallet/simple-deposits");

    /** Pure path test (unit-tested): is this request starting a deposit? */
    public static boolean isDepositStart(String method, String path) {
        if (!"POST".equals(method) || path == null) return false;
        if (EXACT_STARTS.contains(path)) return true;
        return path.startsWith("/api/wallet/deposit/")
                && (path.endsWith("/init") || path.contains("/init/"));
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (isDepositStart(request.getMethod(), request.getRequestURI())) {
            depositPause.requireDepositsOpen();
        }
        return true;
    }
}
