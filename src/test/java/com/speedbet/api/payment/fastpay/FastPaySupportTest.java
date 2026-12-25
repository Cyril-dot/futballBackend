package com.speedbet.api.payment.fastpay;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * FastPay money-critical pure logic: decimal GHS amount matching,
 * Ghana phone/network handling, synthetic email, HMAC-SHA256 webhook
 * signature, status mapping and {status:false,message} errors.
 * No Spring.
 */
class FastPaySupportTest {

    @Test
    void amountIsExactDecimalGhs() {
        assertThat(FastPaySupport.exactAmount(new BigDecimal("10.5")))
                .isEqualByComparingTo("10.50");
        assertThatThrownBy(() -> FastPaySupport.exactAmount(new BigDecimal("1.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FastPaySupport.exactAmount(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FastPaySupport.exactAmount(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void providerAmountMustMatchExactlyInGhs() {
        assertThat(FastPaySupport.amountMatches(10.50, new BigDecimal("10.50"))).isTrue();
        assertThat(FastPaySupport.amountMatches("10.50", new BigDecimal("10.50"))).isTrue();
        assertThat(FastPaySupport.amountMatches(1050, new BigDecimal("10.50"))).isFalse();
        assertThat(FastPaySupport.amountMatches("10.505", new BigDecimal("10.50"))).isFalse();
        assertThat(FastPaySupport.amountMatches("10.49", new BigDecimal("10.50"))).isFalse();
        assertThat(FastPaySupport.amountMatches(null, new BigDecimal("10.50"))).isFalse();
        assertThat(FastPaySupport.amountMatches("abc", new BigDecimal("10.50"))).isFalse();
        assertThat(FastPaySupport.parseProviderAmount("0.20"))
                .isEqualByComparingTo("0.20");
    }

    @Test
    void ghanaPhoneNormalisesAndNetworkAutoDetects() {
        assertThat(FastPaySupport.normaliseGhanaPhone("0241234567")).isEqualTo("+233241234567");
        assertThat(FastPaySupport.normaliseGhanaPhone("+233 20 123 4567")).isEqualTo("+233201234567");
        assertThat(FastPaySupport.normaliseGhanaPhone("12345")).isNull();

        assertThat(FastPaySupport.normaliseNetwork("mtn")).isEqualTo("MTN");
        assertThat(FastPaySupport.normaliseNetwork("vodafone")).isEqualTo("TELECEL");
        assertThat(FastPaySupport.normaliseNetwork("airteltigo")).isEqualTo("AT");
        assertThat(FastPaySupport.networkInvalid("glo")).isTrue();
        assertThat(FastPaySupport.networkForPhone("+233241234567")).isEqualTo("MTN");
        assertThat(FastPaySupport.networkForPhone("+233501234567")).isEqualTo("TELECEL");
        assertThat(FastPaySupport.networkForPhone("+233261234567")).isEqualTo("AT");
        assertThat(FastPaySupport.networkForPhone("+233281234567")).isNull();
    }

    @Test
    void chargeEmailFallsBackToSyntheticCrownBetLocal() {
        assertThat(FastPaySupport.chargeEmail("a@b.com", "+233241234567")).isEqualTo("a@b.com");
        assertThat(FastPaySupport.chargeEmail(null, "+233241234567"))
                .isEqualTo("233241234567@crownbet.local");
    }

    @Test
    void webhookSignatureIsHmacSha256HexOverRawBody() throws Exception {
        String secret = "whsec_test_secret";
        byte[] body = "{\"event\":\"charge.success\",\"reference\":\"cbfp-1\"}"
                .getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal(body));

        assertThat(FastPaySupport.verifySignature(secret, signature, body)).isTrue();
        assertThat(FastPaySupport.verifySignature(secret, "sha256=" + signature, body)).isTrue();
        assertThat(FastPaySupport.verifySignature(secret, signature.toUpperCase(), body)).isTrue();
        // Tampered body, wrong secret and missing pieces all fail closed.
        assertThat(FastPaySupport.verifySignature(secret, signature,
                "{\"event\":\"charge.failed\"}".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(FastPaySupport.verifySignature("other", signature, body)).isFalse();
        assertThat(FastPaySupport.verifySignature("", signature, body)).isFalse();
        assertThat(FastPaySupport.verifySignature(secret, null, body)).isFalse();
        assertThat(FastPaySupport.verifySignature(secret, signature, null)).isFalse();
    }

    @Test
    void providerStatusesMapConservatively() {
        assertThat(FastPaySupport.mapStatus("SUCCESS")).isEqualTo("success");
        assertThat(FastPaySupport.mapStatus("PENDING")).isEqualTo("pending");
        assertThat(FastPaySupport.mapStatus("FAILED")).isEqualTo("failed");
        assertThat(FastPaySupport.mapStatus("something_new")).isEqualTo("pending");
        assertThat(FastPaySupport.mapStatus(null)).isEqualTo("pending");
        assertThat(FastPaySupport.mapNextAction("approve_prompt")).isEqualTo("approve_prompt");
        assertThat(FastPaySupport.mapNextAction("redirect")).isNull();
    }

    @Test
    void errorEnvelopeMessageIsVerbatim() {
        Map<String, Object> error = Map.of("status", false, "message", "Insufficient float");
        assertThat(FastPayClient.failed(error)).isTrue();
        assertThat(FastPayClient.errorMessage(error)).isEqualTo("Insufficient float");
        assertThat(FastPayClient.providerApiException(400, "Insufficient float").getMessage())
                .isEqualTo("Insufficient float");
        assertThat(FastPayClient.failed(Map.of("status", true))).isFalse();
        assertThat(FastPayClient.failed(Map.of())).isFalse();
    }
}
