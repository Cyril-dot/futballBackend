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
            boolean depositsPaused) {
        public static AmountsResponse from(PlatformSetting s, boolean depositsPaused) {
            return new AmountsResponse(
                    s.getMinDepositGhs(),
                    s.getMinStakeGhs(),
                    s.getMaxWinGhs(),
                    s.getMaxWinNgn(),
                    s.getWithdrawalUnlockGhs(),
                    // Unset reads as the env default ₦2,000 — the value
                    // the NGN deposit and withdrawal endpoints enforce.
                    s.getMinDepositNgn() != null ? s.getMinDepositNgn() : new BigDecimal("2000"),
                    depositsPaused);
        }
    }

    /**
     * All five original amounts are required; minDepositNgn is OPTIONAL
     * — a missing or null value keeps the stored value, so older
     * five-field saves keep working untouched.
     */
    public record UpdateAmountsRequest(
            BigDecimal minDepositGhs,
            BigDecimal minStakeGhs,
            BigDecimal maxWinGhs,
            BigDecimal maxWinNgn,
            BigDecimal withdrawalUnlockGhs,
            BigDecimal minDepositNgn) {
    }
}
