package com.speedbet.api.payment;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.superadmin.GhanaGatewayDtos;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.user.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Which Ghana deposit gateway the customer page deposits through.
 * GET /api/wallet/deposit/gateway → {gateway:"AKWAPAY"|"VELORA"|"ONEWALLET"|"OPUSTACK"|"FASTPAY"|"KEVPAY"|"PAYTELLER",
 * enabled:boolean}. Authenticated (anyRequest().authenticated());
 * carries no secrets. CrownBet and 360 Soccer Betting read the super
 * admin's single active gateway; the MSport client reads ONEWALLET
 * while it is selected and AKWAPAY otherwise; other skins always
 * read AKWAPAY.
 */
@RestController
@RequiredArgsConstructor
public class DepositGatewayController {

    private final GhanaGatewayService gatewayService;

    @GetMapping("/api/wallet/deposit/gateway")
    public ResponseEntity<ApiResponse<GhanaGatewayDtos.DepositGatewayResponse>> gateway(
            @AuthenticationPrincipal User user,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.depositView(user, request)));
    }
}
