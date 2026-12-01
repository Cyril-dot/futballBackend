package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin Flutterwave settings (secured by the
 * /api/super-admin/** rule, same as the AkwaPay / SMTP settings
 * controllers). The super admin sets the Nigeria Naira rail here — the
 * Flutterwave v3 secret key and the webhook secret hash — plus a
 * read-only test connection against the Flutterwave v3 API.
 * GET /api/super-admin/settings/flutterwave — current settings, secrets masked, webhook URL shown.
 * PUT /api/super-admin/settings/flutterwave — save the secret key and/or the webhook secret hash;
 * a missing or blank field keeps its stored value.
 * POST /api/super-admin/settings/flutterwave/test-connection — GET /v3/banks/NG with the resolved
 * key; read-only, never a payment, never a transfer.
 */
@RestController
@RequestMapping("/api/super-admin/settings/flutterwave")
@RequiredArgsConstructor
public class SuperAdminFlutterwaveSettingsController {

    private final FlutterwaveSettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<FlutterwaveSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<FlutterwaveSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody FlutterwaveSettingsDtos.UpdateSettingsRequest req) {
        FlutterwaveSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "Flutterwave settings saved."));
    }

    @PostMapping("/test-connection")
    public ResponseEntity<ApiResponse<FlutterwaveSettingsDtos.TestConnectionResponse>> testConnection() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
