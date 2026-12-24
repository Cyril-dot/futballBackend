package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Public read of the platform amounts (covered by the /api/public/**
 * permitAll rule). The app's deposit page and wallet page read this for
 * the min deposit and the withdrawal unlock threshold; nothing sensitive
 * lives here — amounts are platform policy, not user data. Also carries
 * depositsPaused so the deposit wizard can show the paused state
 * before a player starts (additive — older frontends ignore it).
 */
@RestController
@RequestMapping("/api/public/platform-amounts")
@RequiredArgsConstructor
public class PublicPlatformAmountsController {

    private final PlatformSettingsService settingsService;
    private final DepositPauseService depositPause;
    private final GhanaGatewayService ghanaGateway;
    private final OneWalletSettingsService oneWalletSettings;

    @GetMapping
    public ResponseEntity<ApiResponse<PlatformAmountsDtos.AmountsResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(
                PlatformAmountsDtos.AmountsResponse.from(settingsService.current(), depositPause.isPaused(),
                        ghanaGateway.activeGateway().toLowerCase(),
                        oneWalletSettings.nigeriaSelected() && oneWalletSettings.enabled()
                                ? "onewallet" : "flutterwave",
                        oneWalletSettings.ready())));
    }
}
