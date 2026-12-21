package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin PayGate settings (secured by the /api/super-admin/**
 * rule, same as the AkwaPay / Flutterwave settings controllers). The
 * super admin sets the Ghana Mobile Money hosted-checkout rail here —
 * the PayGate secret key and the webhook secret — plus a test
 * connection against the PayGate API.
 * GET /api/super-admin/settings/paygate — current settings, secrets masked, webhook URL shown.
 * PUT /api/super-admin/settings/paygate — save the secret key and/or the webhook secret;
 * a missing or blank field keeps its stored value.
 * POST /api/super-admin/settings/paygate/test-connection — zero-amount
 * probe create (PayGate documents no read-only endpoint); never a
 * payable payment.
 */
@RestController
@RequestMapping("/api/super-admin/settings/paygate")
@RequiredArgsConstructor
public class SuperAdminPayGateSettingsController {

    private final PayGateSettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<PayGateSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<PayGateSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody PayGateSettingsDtos.UpdateSettingsRequest req) {
        PayGateSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "PayGate settings saved."));
    }

    @PostMapping("/test-connection")
    public ResponseEntity<ApiResponse<PayGateSettingsDtos.TestConnectionResponse>> testConnection() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.testConnection()));
    }
}
