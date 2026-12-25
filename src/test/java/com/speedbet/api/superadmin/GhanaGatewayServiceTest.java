package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Single-active Ghana gateway selection: the super admin's stored pick
 * wins, and the no-row default is AkwaPay when its key resolves, else
 * Velora when enabled, else AkwaPay. Pure logic, no Spring.
 */
class GhanaGatewayServiceTest {

    @Test
    void defaultIsAkwaPayWhenItsKeyResolves() {
        assertThat(GhanaGatewayService.resolveDefault(true, true)).isEqualTo("AKWAPAY");
        assertThat(GhanaGatewayService.resolveDefault(true, false)).isEqualTo("AKWAPAY");
    }

    @Test
    void defaultIsVeloraOnlyWhenAkwaPayUnreadyAndVeloraEnabled() {
        assertThat(GhanaGatewayService.resolveDefault(false, true)).isEqualTo("VELORA");
        assertThat(GhanaGatewayService.resolveDefault(false, false)).isEqualTo("AKWAPAY");
    }

    @Test
    void storedPickWinsOverDefault() {
        assertThat(GhanaGatewayService.resolveActive("VELORA", true, false)).isEqualTo("VELORA");
        assertThat(GhanaGatewayService.resolveActive("AKWAPAY", false, true)).isEqualTo("AKWAPAY");
        assertThat(GhanaGatewayService.resolveActive(" velora ", true, true)).isEqualTo("VELORA");
        assertThat(GhanaGatewayService.resolveActive("OPUSTACK", true, true)).isEqualTo("OPUSTACK");
        assertThat(GhanaGatewayService.resolveActive("FASTPAY", true, true)).isEqualTo("FASTPAY");
    }

    @Test
    void missingOrInvalidStoredPickFallsBackToDefault() {
        assertThat(GhanaGatewayService.resolveActive(null, true, true)).isEqualTo("AKWAPAY");
        assertThat(GhanaGatewayService.resolveActive("", false, true)).isEqualTo("VELORA");
        assertThat(GhanaGatewayService.resolveActive("PAYMULTI", false, false)).isEqualTo("AKWAPAY");
    }

    @Test
    void normaliseAcceptsOnlyTheKnownGateways() {
        assertThat(GhanaGatewayService.normalise("AKWAPAY")).isEqualTo("AKWAPAY");
        assertThat(GhanaGatewayService.normalise("velora")).isEqualTo("VELORA");
        assertThat(GhanaGatewayService.normalise("onewallet")).isEqualTo("ONEWALLET");
        assertThat(GhanaGatewayService.normalise(" opustack ")).isEqualTo("OPUSTACK");
        assertThat(GhanaGatewayService.normalise(" fastpay ")).isEqualTo("FASTPAY");
        assertThat(GhanaGatewayService.normalise("both")).isNull();
        assertThat(GhanaGatewayService.normalise(null)).isNull();
        assertThat(GhanaGatewayService.normalise("  ")).isNull();
    }
}
