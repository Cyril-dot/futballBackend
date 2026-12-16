package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin PayMultiGateway settings (secured by the
 * /api/super-admin/** SUPER_ADMIN rule, same as the Flutterwave / AkwaPay
 * settings controllers).
 * GET  /api/super-admin/gateway/paymulti — enabled, baseUrl, masked secrets, webhook URL.
 * PUT  /api/super-admin/gateway/paymulti — save secretKey / webhookSecret / enabled / baseUrl;
 *      blank or absent fields keep their stored value, fields save independently.
 * POST /api/super-admin/gateway/paymulti/test — GET {baseUrl}/balance with the stored key;
 *      read-only, never returns the key.
 */
@RestController
@RequestMapping("/api/super-admin/gateway/paymulti")
@RequiredArgsConstructor
public class SuperAdminPayMultiSettingsController {

    private final PayMultiSettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<PayMultiSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<PayMultiSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody PayMultiSettingsDtos.UpdateSettingsRequest req) {
        PayMultiSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "PayMulti settings saved."));
    }

    @PostMapping("/test")
    public ResponseEntity<ApiResponse<PayMultiSettingsDtos.TestConnectionResponse>> test() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
