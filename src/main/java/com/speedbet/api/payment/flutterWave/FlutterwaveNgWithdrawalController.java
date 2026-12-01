package com.speedbet.api.payment.flutterWave;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.kyc.KycService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import com.speedbet.api.wallet.WithdrawalDto;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Nigerian Naira bank withdrawal (Flutterwave v3 transfers).
 * POST /api/wallet/withdrawals/ng-bank — { amount, bankCode, accountNumber }
 * (accountNumber is the 10-digit NUBAN; the account name is resolved
 * server-side from the provider, never taken from the request). Min
 * ₦2,000. The bank list for the picker is the existing
 * GET /api/wallet/deposit/flutterwave/ng-ussd/banks.
 *
 * KYC gate matches the manual withdrawal endpoint exactly: players need
 * an approved KYC submission when enforcement is on; staff are exempt.
 * (The JwtAuthFilter money gate exact-matches /api/wallet/withdrawals,
 * so this sub-path is enforced here in the controller instead — same
 * condition, same outcome.)
 */
@RestController
@RequestMapping("/api/wallet/withdrawals")
@RequiredArgsConstructor
public class FlutterwaveNgWithdrawalController {

    private final FlutterwaveNgWithdrawalService withdrawalService;
    private final KycService kycService;

    @PostMapping("/ng-bank")
    public ResponseEntity<ApiResponse<WithdrawalDto>> withdrawNgBank(
            @AuthenticationPrincipal User user,
            @RequestBody Map<String, Object> req) {
        if (kycService.isEnforcementEnabled() && user.getRole() == UserRole.USER && !kycService.isVerified(user.getId())) {
            throw ApiException.forbidden(
                    "KYC verification is required before you can withdraw. "
                    + "Complete your identity verification (KYC) first.");
        }
        var amountRaw = req.get("amount");
        if (amountRaw == null) throw ApiException.badRequest("Amount is required");
        BigDecimal amount;
        try {
            amount = new BigDecimal(amountRaw.toString());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Amount must be a valid number");
        }
        var bankCode = req.get("bankCode") != null ? req.get("bankCode").toString().trim() : null;
        var accountNumber = req.get("accountNumber") != null ? req.get("accountNumber").toString().trim() : null;
        WithdrawalDto done = withdrawalService.withdraw(user, amount, bankCode, accountNumber);
        return ResponseEntity.ok(ApiResponse.ok(done,
                "Bank transfer sent to " + done.getAccountName() + "."));
    }
}
