package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Secret normalisation for the Velora Authorization header: the header
 * must always be exactly "Bearer <secret>" — never empty, never doubled.
 */
class VeloraSettingsServiceTest {

    @Test
    void secretNormalisesForBearerHeader() {
        assertThat(VeloraSettingsService.normaliseSecret("sk_live_abc")).isEqualTo("sk_live_abc");
        assertThat(VeloraSettingsService.normaliseSecret("  sk_live_abc  ")).isEqualTo("sk_live_abc");
        assertThat(VeloraSettingsService.normaliseSecret("Bearer sk_live_abc")).isEqualTo("sk_live_abc");
        assertThat(VeloraSettingsService.normaliseSecret("bearer  sk_live_abc ")).isEqualTo("sk_live_abc");
        assertThat(VeloraSettingsService.normaliseSecret(null)).isEmpty();
        assertThat(VeloraSettingsService.normaliseSecret("   ")).isEmpty();
        // Header built from a normalised secret is exact.
        assertThat("Bearer " + VeloraSettingsService.normaliseSecret("Bearer sk_live_abc"))
                .isEqualTo("Bearer sk_live_abc");
    }
}
