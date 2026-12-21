package com.speedbet.api.superadmin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MSport single-active Ghana gateway selection: the super admin's
 * stored pick wins, and the no-row default is always AKWAPAY —
 * today's behaviour until the super admin switches (saving PayGate
 * keys never auto-switches). Pure logic, no Spring.
 */
class MsportGatewayServiceTest {

    @Test
    void defaultIsAlwaysAkwaPay() {
        assertThat(MsportGatewayService.resolveActive(null)).isEqualTo("AKWAPAY");
        assertThat(MsportGatewayService.resolveActive("")).isEqualTo("AKWAPAY");
        assertThat(MsportGatewayService.resolveActive("  ")).isEqualTo("AKWAPAY");
    }

    @Test
    void storedPickWinsOverDefault() {
        assertThat(MsportGatewayService.resolveActive("PAYGATE")).isEqualTo("PAYGATE");
        assertThat(MsportGatewayService.resolveActive("AKWAPAY")).isEqualTo("AKWAPAY");
        assertThat(MsportGatewayService.resolveActive(" paygate ")).isEqualTo("PAYGATE");
    }

    @Test
    void invalidStoredPickFallsBackToAkwaPay() {
        assertThat(MsportGatewayService.resolveActive("VELORA")).isEqualTo("AKWAPAY");
        assertThat(MsportGatewayService.resolveActive("both")).isEqualTo("AKWAPAY");
    }

    @Test
    void normaliseAcceptsOnlyTheTwoGateways() {
        assertThat(MsportGatewayService.normalise("AKWAPAY")).isEqualTo("AKWAPAY");
        assertThat(MsportGatewayService.normalise("paygate")).isEqualTo("PAYGATE");
        assertThat(MsportGatewayService.normalise("velora")).isNull();
        assertThat(MsportGatewayService.normalise("both")).isNull();
        assertThat(MsportGatewayService.normalise(null)).isNull();
        assertThat(MsportGatewayService.normalise("  ")).isNull();
    }
}
