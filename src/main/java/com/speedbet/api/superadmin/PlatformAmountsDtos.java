package com.speedbet.api.superadmin;

import java.math.BigDecimal;

/** Wire shapes for the platform amounts (super-admin tab + public read). */
public final class PlatformAmountsDtos {

    private PlatformAmountsDtos() {
    }

    public record AmountsResponse(
            BigDecimal minDepositGhs,
            BigDecimal minStakeGhs,
            BigDecimal maxWinGhs,
            BigDecimal maxWinNgn,
            BigDecimal withdrawalUnlockGhs,
            BigDecimal minDepositNgn,
            BigDecimal minWithdrawalGhs,
            BigDecimal minWithdrawalNgn,
            boolean depositsPaused,
            String ghanaGateway,
            String nigeriaGateway,
            boolean oneWalletConfigured) {
        public static AmountsResponse from(PlatformSetting s, boolean depositsPaused) {
            return from(s, depositsPaused, "akwapay", "flutterwave", false);
        }

        public static AmountsResponse from(PlatformSetting s, boolean depositsPaused,
                                           String ghanaGateway, String nigeriaGateway,
                                           boolean oneWalletConfigured) {
            return new AmountsResponse(
                    s.getMinDepositGhs(),
                    s.getMinStakeGhs(),
                    s.getMaxWinGhs(),
                    s.getMaxWinNgn(),
                    s.getWithdrawalUnlockGhs(),
                    // Unset reads as the env default ₦2,000 — the value
                    // the NGN deposit and withdrawal endpoints enforce.
                    s.getMinDepositNgn() != null ? s.getMinDepositNgn() : new BigDecimal("2000"),
                    // Unset: Ghana no minimum (0), Nigeria the ₦2,000 floor.
                    s.getMinWithdrawalGhs() != null ? s.getMinWithdrawalGhs() : BigDecimal.ZERO,
                    s.getMinWithdrawalNgn() != null ? s.getMinWithdrawalNgn() : new BigDecimal("2000"),
                    depositsPaused, ghanaGateway, nigeriaGateway, oneWalletConfigured);
        }
    }

    /**
     * All five original amounts are required; minDepositNgn and the
     * min-withdrawal pair are OPTIONAL — a missing or null value keeps
     * the stored value, so older saves keep working untouched. A min
     * withdrawal of 0 means no minimum.
     */
    public record UpdateAmountsRequest(
            BigDecimal minDepositGhs,
            BigDecimal minStakeGhs,
            BigDecimal maxWinGhs,
            BigDecimal maxWinNgn,
            BigDecimal withdrawalUnlockGhs,
            BigDecimal minDepositNgn,
            BigDecimal minWithdrawalGhs,
            BigDecimal minWithdrawalNgn) {
    }
}
