package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deposits-paused switch: no row (or a null flag) reads as deposits
 * OPEN, so deployments that never pause behave exactly as before;
 * only an explicit true pauses. The interceptor path test pins
 * which requests count as STARTING a deposit — completion paths
 * (status, OTP, verify/complete, webhooks, admin approve) must
 * never match, so money already in flight always credits.
 * Pure logic, no Spring.
 */
class DepositPauseServiceTest {

    @Test
    void missingOrNullFlagReadsAsOpen() {
        assertThat(DepositPauseService.resolvePaused(null)).isFalse();
        assertThat(DepositPauseService.resolvePaused(false)).isFalse();
    }

    @Test
    void explicitTruePauses() {
        assertThat(DepositPauseService.resolvePaused(true)).isTrue();
    }

    @Test
    void depositStartsMatchOnEveryRail() {
        // AkwaPay direct push: verify-first, init, checkout variant.
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/akwapay/verify")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/akwapay/init")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/akwapay/checkout")).isTrue();
        // Flutterwave NG: bank transfer VA, USSD, hosted, v4 variants.
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/flutterwave/ng-bank/init/bank-transfer")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/flutterwave/ng-ussd/init")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/flutterwave/ng-hosted/init")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/flutterwave/v4/ng-opay/init")).isTrue();
        // Velora / OpusTack Pay direct creates (no /init suffix).
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/velora")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/opustack")).isTrue();
        // Manual proof submissions (USDT/Binance, bank, simple).
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/binance-deposits")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/bank-deposits")).isTrue();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/simple-deposits")).isTrue();
    }

    @Test
    void completionPathsNeverMatch() {
        // OTP submit and status/verify completion credit in-flight money.
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/akwapay/otp")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("GET", "/api/wallet/deposit/flutterwave/ng/verify")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("GET", "/api/wallet/deposit/flutterwave/gh/status")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/webhooks/akwapay")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/webhooks/flutterwave")).isFalse();
        // OpusTack Pay OTP submit, status poll and webhook complete in-flight money.
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/deposit/opustack/otp")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("GET", "/api/wallet/deposit/opustack/status/cbop-x")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/webhooks/opustack")).isFalse();
        // Admin approve of an already-submitted proof.
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/admin/binance-deposits/abc/approve")).isFalse();
        // Reads and withdrawals are untouched.
        assertThat(DepositPauseInterceptor.isDepositStart("GET", "/api/wallet/binance-deposits")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", "/api/wallet/withdrawals")).isFalse();
        assertThat(DepositPauseInterceptor.isDepositStart("POST", null)).isFalse();
    }
}
