package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin FastPay settings (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the OpusTack settings controller).
 * GET  /api/super-admin/fastpay/settings — {enabled, secretConfigured,
 *      secretMasked, webhookSecretConfigured, webhookSecretMasked,
 *      baseUrl, callbackUrl}; secrets are never returned.
 * PUT  /api/super-admin/fastpay/settings — {enabled?, secretKey?,
 *      webhookSecret?, baseUrl?}; secrets are write-only,
 *      blank/absent keeps the stored value, fields save independently.
 * POST /api/super-admin/fastpay/test-connection — GET /health plus a
 *      verify probe with the stored secret -> {ok, message, health?};
 *      read-only.
 */
@RestController
@RequestMapping("/api/super-admin/fastpay")
@RequiredArgsConstructor
public class SuperAdminFastPaySettingsController {

    private final FastPaySettingsService settingsService;

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<FastPaySettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping("/settings")
    public ResponseEntity<ApiResponse<FastPaySettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody FastPaySettingsDtos.UpdateSettingsRequest req) {
        FastPaySettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "FastPay settings saved."));
    }

    @PostMapping({"/test-connection", "/settings/test-connection"})
    public ResponseEntity<ApiResponse<FastPaySettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
