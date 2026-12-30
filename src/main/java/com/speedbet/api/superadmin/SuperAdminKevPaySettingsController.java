package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin kevPay settings (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the FastPay settings controller).
 * GET  /api/super-admin/kevpay/settings — {enabled, secretConfigured,
 *      secretMasked, webhookSecretConfigured, webhookSecretMasked,
 *      baseUrl, webhookUrl}; secrets are never returned.
 * PUT  /api/super-admin/kevpay/settings — {enabled?, secretKey?,
 *      webhookSecret?, baseUrl?}; secrets are write-only,
 *      blank/absent keeps the stored value, fields save independently.
 *      Saving a secret key auto-registers the webhook endpoint with
 *      kevPay and stores the returned whsec_ encrypted.
 * POST /api/super-admin/kevpay/test-connection — GET /v1/account
 *      with the stored secret -> {ok, message, account?}; read-only.
 */
@RestController
@RequestMapping("/api/super-admin/kevpay")
@RequiredArgsConstructor
public class SuperAdminKevPaySettingsController {

    private final KevPaySettingsService settingsService;

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<KevPaySettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping("/settings")
    public ResponseEntity<ApiResponse<KevPaySettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody KevPaySettingsDtos.UpdateSettingsRequest req) {
        KevPaySettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "kevPay settings saved."));
    }

    @PostMapping({"/test-connection", "/settings/test-connection"})
    public ResponseEntity<ApiResponse<KevPaySettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
