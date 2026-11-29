package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin AkwaPay (ShinobiPay) settings (secured by the
 * /api/super-admin/** rule, same as the AlphaPay / SMTP settings
 * controllers). The super admin sets the Ghana Mobile Money rail here
 * — the ShinobiPay secret key and the webhook secret — plus a
 * read-only test connection against the ShinobiPay API.
 * GET /api/super-admin/settings/akwapay — current settings, secrets masked, webhook URL shown.
 * PUT /api/super-admin/settings/akwapay — save the secret key and/or the webhook secret;
 * a missing or blank field keeps its stored value.
 * POST /api/super-admin/settings/akwapay/test-connection — GET /v1/account with the resolved
 * key; read-only, never a payment, never a payout.
 */
@RestController
@RequestMapping("/api/super-admin/settings/akwapay")
@RequiredArgsConstructor
public class SuperAdminAkwaPaySettingsController {

    private final AkwaPaySettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<AkwaPaySettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<AkwaPaySettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody AkwaPaySettingsDtos.UpdateSettingsRequest req) {
        AkwaPaySettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "AkwaPay settings saved."));
    }

    @PostMapping("/test-connection")
    public ResponseEntity<ApiResponse<AkwaPaySettingsDtos.TestConnectionResponse>> testConnection() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
