package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin single-active Ghana deposit gateway (secured by the
 * /api/super-admin/** SUPER_ADMIN rule, same as the AkwaPay/Velora
 * settings controllers).
 * GET /api/super-admin/gateway/active — {gateway, akwapayReady,
 *     veloraReady, veloraEnabled, onewalletReady, onewalletEnabled,
 *     opustackReady, opustackEnabled, fastpayReady, fastpayEnabled}
 * PUT /api/super-admin/gateway/active
 *     {gateway:"AKWAPAY"|"VELORA"|"ONEWALLET"|"OPUSTACK"|"FASTPAY"} —
 *     persist the one active gateway; the other rail's new CrownBet
 *     deposits are then refused with 409 GATEWAY_INACTIVE.
 */
@RestController
@RequestMapping("/api/super-admin/gateway/active")
@RequiredArgsConstructor
public class SuperAdminGhanaGatewayController {

    private final GhanaGatewayService gatewayService;

    @GetMapping
    public ResponseEntity<ApiResponse<GhanaGatewayDtos.ActiveGatewayResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.activeView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<GhanaGatewayDtos.ActiveGatewayResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody GhanaGatewayDtos.UpdateActiveGatewayRequest req) {
        GhanaGatewayDtos.ActiveGatewayResponse saved = gatewayService.updateActive(
                req != null ? req.gateway() : null,
                admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "Active Ghana deposit gateway saved."));
    }
}
