package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin OpusTack Pay settings (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the Velora settings controller).
 * GET  /api/super-admin/opustack/settings — {enabled, secretConfigured,
 *      secretMasked, baseUrl, callbackUrl}; the secret is never returned.
 * PUT  /api/super-admin/opustack/settings — {enabled?, secretKey?,
 *      baseUrl?}; secretKey is write-only, blank/absent keeps the
 *      stored value, fields save independently.
 * POST /api/super-admin/opustack/test-connection — GET /v1/balance
 *      with the stored secret -> {ok, message, balance?}; read-only.
 */
@RestController
@RequestMapping("/api/super-admin/opustack")
@RequiredArgsConstructor
public class SuperAdminOpusTackSettingsController {

    private final OpusTackSettingsService settingsService;

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<OpusTackSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping("/settings")
    public ResponseEntity<ApiResponse<OpusTackSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody OpusTackSettingsDtos.UpdateSettingsRequest req) {
        OpusTackSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "OpusTack Pay settings saved."));
    }

    @PostMapping("/test-connection")
    public ResponseEntity<ApiResponse<OpusTackSettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
