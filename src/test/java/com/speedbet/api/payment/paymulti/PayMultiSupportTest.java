package com.speedbet.api.payment.paymulti;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Money-critical pure logic: pesewas conversion, network/phone
 * normalisation, webhook HMAC verification (known vector) and status
 * mapping. No Spring, no provider server.
 */
class PayMultiSupportTest {

    @Test
    void pesewasConversionIsExact() {
        assertThat(PayMultiSupport.toPesewas(new BigDecimal("50"))).isEqualTo(5000L);
        assertThat(PayMultiSupport.toPesewas(new BigDecimal("50.25"))).isEqualTo(5025L);
        assertThat(PayMultiSupport.toPesewas(new BigDecimal("20000"))).isEqualTo(2_000_000L);
        assertThat(PayMultiSupport.fromPesewas(5025)).isEqualByComparingTo("50.25");
        assertThatThrownBy(() -> PayMultiSupport.toPesewas(new BigDecimal("10.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PayMultiSupport.toPesewas(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void networkVariantsNormalise() {
        assertThat(PayMultiSupport.normaliseNetwork("MTN")).isEqualTo("mtn");
        assertThat(PayMultiSupport.normaliseNetwork("TELECEL")).isEqualTo("telecel");
        assertThat(PayMultiSupport.normaliseNetwork("AIRTELTIGO")).isEqualTo("airteltigo");
        assertThat(PayMultiSupport.normaliseNetwork("AT")).isEqualTo("airteltigo");
        assertThat(PayMultiSupport.normaliseNetwork("G-MONEY")).isEqualTo("gmoney");
        assertThat(PayMultiSupport.normaliseNetwork("orange")).isNull();
    }

    @Test
    void ghanaPhoneNormalisesToE164() {
        assertThat(PayMultiSupport.normaliseGhanaPhone("0244123456")).isEqualTo("+233244123456");
        assertThat(PayMultiSupport.normaliseGhanaPhone("+233 24 412 3456")).isEqualTo("+233244123456");
        assertThat(PayMultiSupport.normaliseGhanaPhone("233244123456")).isEqualTo("+233244123456");
        assertThat(PayMultiSupport.normaliseGhanaPhone("+2348012345678")).isNull();
        assertThat(PayMultiSupport.normaliseGhanaPhone("12345")).isNull();
    }

    @Test
    void webhookSignatureKnownVector() {
        byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}"
                .getBytes(StandardCharsets.UTF_8);
        String header = "t=1700000000,"
                + "v1=c8d15db174fa1bc337031ac717a2b4f1c7bf69a8e16dbd58613105c29996facd";
        assertThat(PayMultiSupport.verifySignature("whsec_testsecret", header, body, 1700000000L)).isTrue();
        assertThat(PayMultiSupport.verifySignature("whsec_testsecret", header, body, 1700000300L)).isTrue();
        // Older than 5 minutes: replay, rejected.
        assertThat(PayMultiSupport.verifySignature("whsec_testsecret", header, body, 1700000301L)).isFalse();
        assertThat(PayMultiSupport.verifySignature("whsec_wrong", header, body, 1700000000L)).isFalse();
        assertThat(PayMultiSupport.verifySignature("", header, body, 1700000000L)).isFalse();
        assertThat(PayMultiSupport.verifySignature("whsec_testsecret", null, body, 1700000000L)).isFalse();
    }

    @Test
    void statusMappingNeverInventsSuccess() {
        assertThat(PayMultiSupport.mapStatus("requires_payment_method")).isEqualTo("pending");
        assertThat(PayMultiSupport.mapStatus("processing")).isEqualTo("processing");
        assertThat(PayMultiSupport.mapStatus("succeeded")).isEqualTo("succeeded");
        assertThat(PayMultiSupport.mapStatus("failed")).isEqualTo("failed");
        assertThat(PayMultiSupport.mapStatus("canceled")).isEqualTo("failed");
        assertThat(PayMultiSupport.mapStatus("reversed")).isEqualTo("failed");
        assertThat(PayMultiSupport.mapStatus("something_new")).isEqualTo("processing");
    }
}
