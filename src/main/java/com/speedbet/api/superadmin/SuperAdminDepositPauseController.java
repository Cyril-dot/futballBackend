package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Super-admin deposits-paused switch (secured by the
 * /api/super-admin/** rule).
 * GET /api/super-admin/deposits/paused — { paused }
 * PUT /api/super-admin/deposits/paused { paused } — flip the switch.
 * The deposit wizard reads the same flag off the public
 * platform-amounts response (depositsPaused).
 */
@RestController
@RequestMapping("/api/super-admin/deposits/paused")
@RequiredArgsConstructor
public class SuperAdminDepositPauseController {

    private final DepositPauseService depositPause;

    @GetMapping
    public ResponseEntity<ApiResponse<DepositPauseDtos.PausedResponse>> get() {
        return ResponseEntity.ok(ApiResponse.ok(
                new DepositPauseDtos.PausedResponse(depositPause.isPaused())));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<DepositPauseDtos.PausedResponse>> update(
            @AuthenticationPrincipal User admin,
            @RequestBody DepositPauseDtos.UpdatePausedRequest req) {
        if (req == null || req.paused() == null) {
            throw ApiException.badRequest("Send paused as true or false.");
        }
        return ResponseEntity.ok(ApiResponse.ok(
                depositPause.updatePaused(req.paused(), admin != null ? admin.getEmail() : null),
                req.paused() ? "Deposits paused." : "Deposits reopened."));
    }
}
