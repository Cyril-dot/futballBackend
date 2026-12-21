package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin MSport single-active Ghana deposit gateway (secured by
 * the /api/super-admin/** SUPER_ADMIN rule, same as the AkwaPay/
 * PayGate settings controllers). MSport's mirror of CrownBet's
 * /api/super-admin/gateway/active — separate selection, separate
 * table, CrownBet untouched.
 * GET /api/super-admin/msport-gateway/active — {gateway,
 *     akwapayReady, paygateReady}
 * PUT /api/super-admin/msport-gateway/active {gateway:"AKWAPAY"|
 *     "PAYGATE"} — persist the one active gateway; the other rail's
 *     new MSport deposits are then refused with 409 GATEWAY_INACTIVE.
 *     Switching to PAYGATE is refused (400) while no PayGate secret
 *     key is configured.
 */
@RestController
@RequestMapping("/api/super-admin/msport-gateway/active")
@RequiredArgsConstructor
public class SuperAdminMsportGatewayController {

    private final MsportGatewayService gatewayService;

    @GetMapping
    public ResponseEntity<ApiResponse<MsportGatewayDtos.ActiveGatewayResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.activeView()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<MsportGatewayDtos.ActiveGatewayResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody MsportGatewayDtos.UpdateActiveGatewayRequest req) {
        MsportGatewayDtos.ActiveGatewayResponse saved = gatewayService.updateActive(
                req != null ? req.gateway() : null,
                admin != null ? admin.getEmail() : null);
        return ResponseEntity.ok(ApiResponse.ok(saved, "Active Ghana deposit gateway saved."));
    }
}
