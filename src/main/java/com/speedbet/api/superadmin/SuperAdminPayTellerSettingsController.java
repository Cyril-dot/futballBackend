package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin PayTeller settings (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the KevPay settings controller).
 * GET  /api/super-admin/payteller/settings — {enabled,
 *      apiKeyConfigured, apiKeyMasked, merchantIdConfigured,
 *      merchantIdMasked, usernameConfigured, usernameMasked,
 *      webhookSecretConfigured, webhookSecretMasked, configured,
 *      ready, baseUrl, webhookUrl}; secrets are never returned.
 * PUT  /api/super-admin/payteller/settings — {enabled?, apiKey?,
 *      merchantId?, username?, webhookSecret?, baseUrl?};
 *      credentials are write-only, blank/absent keeps the stored
 *      value, fields save independently. A supplied merchantId must
 *      match TTM-\d{8}.
 * POST /api/super-admin/payteller/test-connection — read-only probe
 *      GET /payments/{probe-reference} with the stored credentials
 *      -> {ok, message, providerStatus}; never moves money.
 */
@RestController
@RequestMapping("/api/super-admin/payteller")
@RequiredArgsConstructor
public class SuperAdminPayTellerSettingsController {

    private final PayTellerSettingsService settingsService;

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<PayTellerSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping("/settings")
    public ResponseEntity<ApiResponse<PayTellerSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody PayTellerSettingsDtos.UpdateSettingsRequest req) {
        PayTellerSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "PayTeller settings saved."));
    }

    @PostMapping({"/test-connection", "/settings/test-connection"})
    public ResponseEntity<ApiResponse<PayTellerSettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
