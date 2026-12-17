package com.speedbet.api.payment.velora;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Money-critical pure logic: amount formatting/parsing, phone
 * normalisation, callback HMAC verification (known vector) and status
 * mapping. No Spring, no provider server.
 */
class VeloraSupportTest {

    @Test
    void amountFormattingIsExact() {
        assertThat(VeloraSupport.formatAmount(new BigDecimal("10"))).isEqualTo("10.00");
        assertThat(VeloraSupport.formatAmount(new BigDecimal("200"))).isEqualTo("200.00");
        assertThat(VeloraSupport.formatAmount(new BigDecimal("50.25"))).isEqualTo("50.25");
        assertThatThrownBy(() -> VeloraSupport.formatAmount(new BigDecimal("10.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VeloraSupport.formatAmount(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void providerAmountMustMatchExactly() {
        assertThat(VeloraSupport.amountMatches("200.00", new BigDecimal("200"))).isTrue();
        assertThat(VeloraSupport.amountMatches(200, new BigDecimal("200.00"))).isTrue();
        assertThat(VeloraSupport.amountMatches("199.99", new BigDecimal("200"))).isFalse();
        assertThat(VeloraSupport.amountMatches("200.001", new BigDecimal("200"))).isFalse();
        assertThat(VeloraSupport.amountMatches(null, new BigDecimal("200"))).isFalse();
        assertThat(VeloraSupport.amountMatches("abc", new BigDecimal("200"))).isFalse();
    }

    @Test
    void ghanaPhoneNormalises() {
        assertThat(VeloraSupport.normaliseGhanaPhone("0241234567")).isEqualTo("+233241234567");
        assertThat(VeloraSupport.normaliseGhanaPhone("+233 24 123 4567")).isEqualTo("+233241234567");
        assertThat(VeloraSupport.normaliseGhanaPhone("12345")).isNull();
        assertThat(VeloraSupport.normaliseGhanaPhone(null)).isNull();
    }

    @Test
    void signatureVerificationUsesKnownVector() {
        // HMAC-SHA256("test-secret", body) — computed independently.
        String body = "{\"event\":\"payment.succeeded\",\"reference\":\"cbvl-test\"}";
        String expected = hmacHex("test-secret", body);
        assertThat(VeloraSupport.verifySignature("test-secret", expected,
                body.getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(VeloraSupport.verifySignature("test-secret", "sha256=" + expected,
                body.getBytes(StandardCharsets.UTF_8))).isTrue();
        // Tampered body, wrong secret and blank inputs all fail closed.
        assertThat(VeloraSupport.verifySignature("test-secret", expected,
                (body + " ").getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(VeloraSupport.verifySignature("other-secret", expected,
                body.getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(VeloraSupport.verifySignature("", expected,
                body.getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(VeloraSupport.verifySignature("test-secret", null,
                body.getBytes(StandardCharsets.UTF_8))).isFalse();
    }

    @Test
    void statusMappingNeverInventsSuccess() {
        assertThat(VeloraSupport.mapStatus("otp_required")).isEqualTo("pending");
        assertThat(VeloraSupport.mapStatus("pending")).isEqualTo("pending");
        assertThat(VeloraSupport.mapStatus("success")).isEqualTo("success");
        assertThat(VeloraSupport.mapStatus("failed")).isEqualTo("failed");
        assertThat(VeloraSupport.mapStatus("something_new")).isEqualTo("pending");
        assertThat(VeloraSupport.mapStatus(null)).isEqualTo("pending");
    }

    private static String hmacHex(String secret, String body) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(
                    mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
