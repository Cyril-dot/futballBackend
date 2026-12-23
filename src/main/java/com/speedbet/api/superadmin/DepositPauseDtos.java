package com.speedbet.api.superadmin;

/** Wire shapes for the super-admin deposits-paused switch. */
public final class DepositPauseDtos {

    private DepositPauseDtos() {
    }

    /** Current state: true while deposits are paused. */
    public record PausedResponse(boolean paused) {
    }

    /** Update: paused is required (true pauses, false reopens). */
    public record UpdatePausedRequest(Boolean paused) {
    }
}
