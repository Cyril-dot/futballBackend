package com.speedbet.api.payment.opustack;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OpusTack Pay money-critical pure logic: pesewa conversion, exact
 * amount matching, Ghana phone/network handling, synthetic email,
 * HMAC-SHA512 webhook signature and status mapping. No Spring.
 */
class OpusTackSupportTest {

    @Test
    void ghsConvertsToExactPesewas() {
        assertThat(OpusTackSupport.toPesewas(new BigDecimal("1.00"))).isEqualTo(100L);
        assertThat(OpusTackSupport.toPesewas(new BigDecimal("10.50"))).isEqualTo(1050L);
        assertThat(OpusTackSupport.toPesewas(new BigDecimal("20000"))).isEqualTo(2_000_000L);
        assertThatThrownBy(() -> OpusTackSupport.toPesewas(new BigDecimal("1.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OpusTackSupport.toPesewas(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OpusTackSupport.toPesewas(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void providerAmountMustMatchExactlyInPesewas() {
        assertThat(OpusTackSupport.amountMatches(1050, 1050L)).isTrue();
        assertThat(OpusTackSupport.amountMatches("1050", 1050L)).isTrue();
        assertThat(OpusTackSupport.amountMatches(1050.0, 1050L)).isTrue();
        // A GHS-denominated 10.50 must never match 1050 pesewas, and a
        // fractional pesewa never matches anything.
        assertThat(OpusTackSupport.amountMatches("10.50", 1050L)).isFalse();
        assertThat(OpusTackSupport.amountMatches(1049, 1050L)).isFalse();
        assertThat(OpusTackSupport.amountMatches(null, 1050L)).isFalse();
        assertThat(OpusTackSupport.amountMatches("abc", 1050L)).isFalse();
    }

    @Test
    void ghanaPhoneNormalisesToE164() {
        assertThat(OpusTackSupport.normaliseGhanaPhone("0241234567")).isEqualTo("+233241234567");
        assertThat(OpusTackSupport.normaliseGhanaPhone("+233 24 123 4567")).isEqualTo("+233241234567");
        assertThat(OpusTackSupport.normaliseGhanaPhone("233241234567")).isEqualTo("+233241234567");
        assertThat(OpusTackSupport.normaliseGhanaPhone("12345")).isNull();
        assertThat(OpusTackSupport.normaliseGhanaPhone(null)).isNull();
    }

    @Test
    void networkValidatesAliasesAndAutoDetectsFromPrefix() {
        assertThat(OpusTackSupport.normaliseNetwork("mtn")).isEqualTo("MTN");
        assertThat(OpusTackSupport.normaliseNetwork("Telecel")).isEqualTo("TELECEL");
        assertThat(OpusTackSupport.normaliseNetwork("vodafone")).isEqualTo("TELECEL");
        assertThat(OpusTackSupport.normaliseNetwork("AT")).isEqualTo("AT");
        assertThat(OpusTackSupport.normaliseNetwork("airteltigo")).isEqualTo("AT");
        assertThat(OpusTackSupport.normaliseNetwork("")).isNull();
        assertThat(OpusTackSupport.networkInvalid("glo")).isTrue();
        assertThat(OpusTackSupport.networkInvalid("")).isFalse();
        assertThat(OpusTackSupport.networkInvalid("MTN")).isFalse();

        assertThat(OpusTackSupport.networkForPhone("+233241234567")).isEqualTo("MTN");
        assertThat(OpusTackSupport.networkForPhone("+233591234567")).isEqualTo("MTN");
        assertThat(OpusTackSupport.networkForPhone("+233201234567")).isEqualTo("TELECEL");
        assertThat(OpusTackSupport.networkForPhone("+233501234567")).isEqualTo("TELECEL");
        assertThat(OpusTackSupport.networkForPhone("+233261234567")).isEqualTo("AT");
        assertThat(OpusTackSupport.networkForPhone("+233571234567")).isEqualTo("AT");
        assertThat(OpusTackSupport.networkForPhone("+233281234567")).isNull();
        assertThat(OpusTackSupport.networkForPhone(null)).isNull();
    }

    @Test
    void chargeEmailFallsBackToSyntheticCrownBetLocal() {
        assertThat(OpusTackSupport.chargeEmail("a@b.com", "+233241234567")).isEqualTo("a@b.com");
        assertThat(OpusTackSupport.chargeEmail(null, "+233241234567"))
                .isEqualTo("233241234567@crownbet.local");
        assertThat(OpusTackSupport.chargeEmail("  ", "+233241234567"))
                .isEqualTo("233241234567@crownbet.local");
    }

    @Test
    void webhookSignatureIsHmacSha512OverRawBody() throws Exception {
        String secret = "sk_test_secret";
        byte[] body = "{\"event\":\"charge.success\"}".getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        String signature = HexFormat.of().formatHex(mac.doFinal(body));

        assertThat(OpusTackSupport.verifySignature(secret, signature, body)).isTrue();
        assertThat(OpusTackSupport.verifySignature(secret, "sha512=" + signature, body)).isTrue();
        assertThat(OpusTackSupport.verifySignature(secret, signature.toUpperCase(), body)).isTrue();
        // Tampered body, wrong secret and missing pieces all fail closed.
        assertThat(OpusTackSupport.verifySignature(secret, signature,
                "{\"event\":\"charge.failed\"}".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(OpusTackSupport.verifySignature("other", signature, body)).isFalse();
        assertThat(OpusTackSupport.verifySignature("", signature, body)).isFalse();
        assertThat(OpusTackSupport.verifySignature(secret, null, body)).isFalse();
        assertThat(OpusTackSupport.verifySignature(secret, signature, null)).isFalse();
    }

    @Test
    void statusAndNextActionMapConservatively() {
        assertThat(OpusTackSupport.mapStatus("success")).isEqualTo("success");
        assertThat(OpusTackSupport.mapStatus("failed")).isEqualTo("failed");
        assertThat(OpusTackSupport.mapStatus("reversed")).isEqualTo("failed");
        assertThat(OpusTackSupport.mapStatus("pending")).isEqualTo("pending");
        assertThat(OpusTackSupport.mapStatus("something_new")).isEqualTo("pending");
        assertThat(OpusTackSupport.mapStatus(null)).isEqualTo("pending");

        assertThat(OpusTackSupport.mapNextAction("approve_prompt")).isEqualTo("approve_prompt");
        assertThat(OpusTackSupport.mapNextAction("submit_otp")).isEqualTo("submit_otp");
        assertThat(OpusTackSupport.mapNextAction("redirect")).isNull();
        assertThat(OpusTackSupport.mapNextAction(null)).isNull();
    }
}
