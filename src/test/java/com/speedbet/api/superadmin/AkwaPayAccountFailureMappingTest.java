package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the ShinobiPay account-read failure mapping in
 * {@link AkwaPaySettingsService#mapAccountFailure}: a rejected key, an
 * unreachable host and a rate limit are three different outcomes — they
 * must never collapse into one generic reason. The mapping is a pure
 * function, so it is tested without a ShinobiPay server.
 */
class AkwaPayAccountFailureMappingTest {

    @Test
    void rejectedKeyMapsToAuthFailed() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                401, "{\"error\":{\"message\":\"Invalid API key\"}}", null);
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_AUTH_FAILED");
        assertThat(failure.message()).contains("secret key");
    }

    @Test
    void forbiddenKeyMapsToForbidden() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                403, "{\"error\":{\"message\":\"Forbidden\"}}", null);
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_FORBIDDEN");
    }

    @Test
    void missingEndpointMapsToNotFound() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                404, "{\"error\":{\"message\":\"not_found\"}}", null);
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_NOT_FOUND");
        assertThat(failure.message()).contains("base URL");
    }

    @Test
    void rateLimitMapsToRateLimited() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                429, "{\"error\":{\"message\":\"rate_limited\"}}", null);
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_RATE_LIMITED");
        assertThat(failure.message()).contains("limiting");
    }

    @Test
    void unreachableHostMapsToUnreachable() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                null, null, new RuntimeException("Connection refused"));
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_UNREACHABLE");
        assertThat(failure.message()).contains("Could not reach ShinobiPay");
    }

    @Test
    void unknownHostMapsToUnreachable() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                null, null, new RuntimeException(new java.net.UnknownHostException("akwapayapi.onrender.com")));
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_UNREACHABLE");
    }

    @Test
    void authAndUnreachableAreDifferentOutcomes() {
        var auth = AkwaPaySettingsService.mapAccountFailure(
                401, "{\"error\":{\"message\":\"Invalid API key\"}}", null);
        var unreachable = AkwaPaySettingsService.mapAccountFailure(
                null, null, new RuntimeException("Connection refused"));
        assertThat(auth.code()).isNotEqualTo(unreachable.code());
    }

    @Test
    void serverErrorKeepsTheProviderReason() {
        var failure = AkwaPaySettingsService.mapAccountFailure(
                502, "{\"error\":{\"message\":\"gateway_unavailable\"}}", null);
        assertThat(failure.code()).isEqualTo("SHINOBIPAY_FAILED");
        assertThat(failure.message()).contains("gateway_unavailable");
    }
}
