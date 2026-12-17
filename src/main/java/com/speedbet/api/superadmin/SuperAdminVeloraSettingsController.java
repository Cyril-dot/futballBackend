package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin Velora settings (secured by the /api/super-admin/**
 * SUPER_ADMIN rule, same as the AkwaPay settings controller).
 * GET  /api/super-admin/gateway/velora — enabled, baseUrl, approvedDomain,
 *      masked secret, callback URL.
 * PUT  /api/super-admin/gateway/velora — save secretKey / approvedDomain /
 *      enabled / baseUrl; blank or absent fields keep their stored value,
 *      fields save independently.
 * POST /api/super-admin/gateway/velora/test — GET {baseUrl}/businesses/me/
 *      with the stored secret; read-only, never returns the secret.
 */
@RestController
@RequestMapping("/api/super-admin/gateway/velora")
@RequiredArgsConstructor
public class SuperAdminVeloraSettingsController {

    private final VeloraSettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<VeloraSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<VeloraSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody VeloraSettingsDtos.UpdateSettingsRequest req) {
        VeloraSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "Velora settings saved."));
    }

    @PostMapping("/test")
    public ResponseEntity<ApiResponse<VeloraSettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
