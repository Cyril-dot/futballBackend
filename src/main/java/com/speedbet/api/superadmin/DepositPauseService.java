package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * The super admin's deposits-paused switch (owner order 2026-12-23).
 * Paused blocks STARTING a deposit on every rail (enforced centrally
 * by DepositPauseInterceptor); completion for money already in
 * flight — status polls, OTP submit, webhooks, callbacks, admin
 * approve of already-submitted proofs — is never blocked, so a
 * payment already made always credits. Withdrawals and bets are
 * untouched. No row = deposits open, so deployments that never
 * pause behave exactly as before.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DepositPauseService {

    public static final String DEPOSITS_PAUSED = "DEPOSITS_PAUSED";

    private final DepositPauseSettingsRepository settings;

    // ─── Pure logic (unit-tested) ─────────────────────────────────────────

    /** Stored flag wins; a missing row or null flag reads as open. */
    public static boolean resolvePaused(Boolean stored) {
        return Boolean.TRUE.equals(stored);
    }

    // ─── State ────────────────────────────────────────────────────────────

    /** True while deposits are paused. Never throws — an unreadable row reads as open. */
    public boolean isPaused() {
        try {
            return settings.findById(DepositPauseSettings.SINGLETON_ID)
                    .map(row -> resolvePaused(row.getDepositsPaused()))
                    .orElse(false);
        } catch (Exception e) {
            log.warn("deposit pause: settings unreadable — reading as open: {}", e.getMessage());
            return false;
        }
    }

    /** Persist the super admin's switch. */
    @Transactional
    public DepositPauseDtos.PausedResponse updatePaused(boolean paused, String updatedBy) {
        DepositPauseSettings row = settings.findById(DepositPauseSettings.SINGLETON_ID)
                .orElseGet(() -> DepositPauseSettings.builder()
                        .id(DepositPauseSettings.SINGLETON_ID).build());
        row.setDepositsPaused(paused);
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        log.info("deposit pause: deposits {} by {}", paused ? "PAUSED" : "reopened", updatedBy);
        return new DepositPauseDtos.PausedResponse(paused);
    }

    // ─── Enforcement (starting a deposit only) ────────────────────────────

    /** Refuse a new deposit while paused. Player wording names no gateway. */
    public void requireDepositsOpen() {
        if (isPaused()) {
            throw new ApiException(
                    "Deposits are currently paused. Please try again later.",
                    HttpStatus.CONFLICT, DEPOSITS_PAUSED);
        }
    }
}
