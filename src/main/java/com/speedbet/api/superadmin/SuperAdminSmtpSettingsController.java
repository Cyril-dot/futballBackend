package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin SMTP settings (secured by the /api/super-admin/**
 * rule, same as the Reoon / AlphaPay settings
 * controllers). The super admin sets the Gmail SMTP credentials here
 * — host, port, Gmail address, the 16-character app password and the
 * from address. There is no switch any more: saving credentials
 * turns OTP verification on for MSport (credentials present
 * means ON); the stored {@code enabled} value is display only.
 * GET /api/super-admin/settings/smtp — current settings, password masked.
 * PUT /api/super-admin/settings/smtp — save credentials; a missing or
 * blank password keeps its stored value. A save that leaves a
 * username and a password in place flips {@code enabled} on
 * server-side.
 */
@RestController
@RequestMapping("/api/super-admin/settings/smtp")
@RequiredArgsConstructor
public class SuperAdminSmtpSettingsController {

    private final SmtpSettingsService settingsService;

    @GetMapping
    public ResponseEntity<ApiResponse<SmtpSettingsDtos.SettingsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(settingsService.maskedView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<SmtpSettingsDtos.SettingsResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody SmtpSettingsDtos.UpdateSettingsRequest req) {
        SmtpSettingsDtos.SettingsResponse saved =
                settingsService.update(req, admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "SMTP settings saved."));
    }
}
