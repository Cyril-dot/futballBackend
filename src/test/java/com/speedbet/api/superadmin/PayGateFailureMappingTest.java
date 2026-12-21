package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the PayGate failure mapping in
 * {@link PayGateSettingsService#mapPayGateFailure}: a rejected key
 * (401), an unapproved account (403), an unreachable host and a rate
 * limit are different outcomes — they must never collapse into one
 * generic reason, and the player wording must never name the gateway
 * or the account's approval state. The mapping is a pure function, so
 * it is tested without a PayGate server.
 */
class PayGateFailureMappingTest {

    @Test
    void rejectedKeyMapsToAuthFailed() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                401, "{\"message\":\"Invalid API key\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_AUTH_FAILED");
        assertThat(failure.adminMessage()).contains("secret key");
        assertThat(failure.playerMessage()).doesNotContain("PayGate");
    }

    @Test
    void unapprovedAccountMapsToUnapproved() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                403, "{\"message\":\"Account not approved\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_UNAPPROVED");
        assertThat(failure.adminMessage()).contains("not approved");
        assertThat(failure.playerMessage()).doesNotContain("approved");
    }

    @Test
    void authAndUnapprovedAreDifferentOutcomes() {
        var auth = PayGateSettingsService.mapPayGateFailure(401, null, null);
        var unapproved = PayGateSettingsService.mapPayGateFailure(403, null, null);
        assertThat(auth.code()).isNotEqualTo(unapproved.code());
    }

    @Test
    void missingEndpointMapsToNotFound() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                404, "{\"message\":\"not_found\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_NOT_FOUND");
        assertThat(failure.adminMessage()).contains("PAYGATE_BASE_URL");
    }

    @Test
    void rateLimitMapsToRateLimited() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                429, "{\"message\":\"rate_limited\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_RATE_LIMITED");
    }

    @Test
    void unreachableHostMapsToUnreachable() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                null, null, new RuntimeException("Connection refused"));
        assertThat(failure.code()).isEqualTo("PAYGATE_UNREACHABLE");
        assertThat(failure.adminMessage()).contains("Could not reach PayGate");
        assertThat(failure.playerMessage()).doesNotContain("PayGate");
    }

    @Test
    void unknownHostMapsToUnreachable() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                null, null, new RuntimeException(new java.net.UnknownHostException("n9wg2uzquj.zite.so")));
        assertThat(failure.code()).isEqualTo("PAYGATE_UNREACHABLE");
    }

    @Test
    void rejectedKeepsTheProviderReason() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                400, "{\"message\":\"amount must be at least 1\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_REJECTED");
        assertThat(failure.adminMessage()).contains("amount must be at least 1");
        assertThat(failure.playerMessage()).contains("amount must be at least 1");
    }

    @Test
    void serverErrorKeepsTheProviderReason() {
        var failure = PayGateSettingsService.mapPayGateFailure(
                502, "{\"error\":\"gateway_unavailable\"}", null);
        assertThat(failure.code()).isEqualTo("PAYGATE_FAILED");
        assertThat(failure.adminMessage()).contains("gateway_unavailable");
    }
}
