package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.payment.onewallet.OneWalletService;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Super-admin One Wallet panel (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the AkwaPay/Velora settings controllers).
 * The secret key is saved here only, returned masked, never logged.
 * Ghana deposits additionally need ONEWALLET picked as the single
 * active Ghana gateway (PUT /api/super-admin/gateway/active).
 *
 *   GET  /api/super-admin/onewallet/settings
 *        -> {configured, maskedKey, mode, enabled, baseUrl, webhookUrl,
 *            ghanaSelected, nigeriaSelected, activeGhanaGateway, ...}
 *   PUT  /api/super-admin/onewallet/settings {secretKey, enabled, baseUrl, webhookUrl}
 *   POST /api/super-admin/onewallet/test            GET /v1/account verbatim
 *   POST /api/super-admin/onewallet/register-webhook  POST /v1/webhook_endpoints
 *   GET  /api/super-admin/onewallet/deposit-fee     provider body verbatim
 *   GET  /api/super-admin/onewallet/withdrawal-fee  provider body verbatim
 *   POST /api/super-admin/onewallet/payout {amountMinor, currency, destination?}
 *        Ghana pays ONLY the saved MoMo payout account — this cannot
 *        pay bettors. Nigeria needs the resolved bank destination.
 *   GET  /api/super-admin/onewallet/nigeria-banks
 *   GET  /api/super-admin/onewallet/banks?country=NG
 *   POST /api/super-admin/onewallet/nigeria-bank/resolve {bankCode, accountNumber}
 *   POST /api/super-admin/onewallet/refunds/request {reference, phone, reason}
 *   GET  /api/super-admin/onewallet/refunds/status/{id}
 *
 * Payment links are dashboard-only at One Wallet (guide §16) — there
 * is no API for them and none is invented here.
 */
@RestController
@RequiredArgsConstructor
public class SuperAdminOneWalletController {

    private final OneWalletSettingsService settingsService;
    private final OneWalletService oneWalletService;

    @GetMapping({"/api/super-admin/onewallet/settings",
            "/api/super-admin/gateway/onewallet"})
    public ResponseEntity<ApiResponse<OneWalletSettingsDtos.SettingsResponse>> getSettings() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping({"/api/super-admin/onewallet/settings",
            "/api/super-admin/gateway/onewallet"})
    public ResponseEntity<ApiResponse<OneWalletSettingsDtos.SettingsResponse>> updateSettings(
            @AuthenticationPrincipal User admin,
            @RequestBody OneWalletSettingsDtos.UpdateSettingsRequest req) {
        OneWalletSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "One Wallet settings saved."));
    }

    @PostMapping({"/api/super-admin/onewallet/test",
            "/api/super-admin/onewallet/test-connection"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> test() {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.testConnection()));
    }

    @PostMapping("/api/super-admin/onewallet/register-webhook")
    public ResponseEntity<ApiResponse<Map<String, Object>>> registerWebhook() {
        return ResponseEntity.ok(ApiResponse.ok(
                oneWalletService.registerWebhook(), "One Wallet webhook registered."));
    }

    @GetMapping("/api/super-admin/onewallet/pending")
    public ResponseEntity<ApiResponse<java.util.List<Map<String, Object>>>> pending() {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.pendingIntents()));
    }

    @GetMapping("/api/super-admin/onewallet/fee-quote")
    public ResponseEntity<ApiResponse<Map<String, Object>>> feeQuote(
            @RequestParam java.math.BigDecimal amount,
            @RequestParam(required = false) String currency) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.feeQuote(amount, currency)));
    }

    @GetMapping("/api/super-admin/onewallet/deposit-fee")
    public ResponseEntity<ApiResponse<Map<String, Object>>> depositFee() {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.depositFee()));
    }

    @GetMapping("/api/super-admin/onewallet/withdrawal-fee")
    public ResponseEntity<ApiResponse<Map<String, Object>>> withdrawalFee() {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.withdrawalFee()));
    }

    @PostMapping("/api/super-admin/onewallet/payout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> payout(
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.payout(req)));
    }

    @GetMapping("/api/super-admin/onewallet/nigeria-banks")
    public ResponseEntity<ApiResponse<Map<String, Object>>> nigeriaBanks() {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.nigeriaBanks()));
    }

    @GetMapping("/api/super-admin/onewallet/banks")
    public ResponseEntity<ApiResponse<Map<String, Object>>> banks(
            @RequestParam(required = false) String country) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.banks(country)));
    }

    @PostMapping("/api/super-admin/onewallet/nigeria-bank/resolve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resolveNigeriaBank(
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.resolveNigeriaBank(req)));
    }

    @PostMapping("/api/super-admin/onewallet/refunds/request")
    public ResponseEntity<ApiResponse<Map<String, Object>>> requestRefund(
            @RequestBody Map<String, Object> req) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.requestRefund(req)));
    }

    @GetMapping("/api/super-admin/onewallet/refunds/status/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> refundStatus(
            @PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(oneWalletService.refundStatus(id)));
    }
}
