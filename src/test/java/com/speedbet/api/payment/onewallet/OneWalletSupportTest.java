package com.speedbet.api.payment.onewallet;

import com.speedbet.api.superadmin.OneWalletSettingsCrypto;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OneWalletSupportTest {

    // ─── Minor units / fees on top ────────────────────────────────────────

    @Test
    void majorToMinorIsExact() {
        assertThat(OneWalletSupport.toMinor(new BigDecimal("250"))).isEqualTo(25000L);
        assertThat(OneWalletSupport.toMinor(new BigDecimal("250.50"))).isEqualTo(25050L);
        assertThat(OneWalletSupport.toMinor(new BigDecimal("0.01"))).isEqualTo(1L);
        assertThat(OneWalletSupport.toMajor(25000L)).isEqualByComparingTo("250.00");
        assertThat(OneWalletSupport.toMajor(9843L)).isEqualByComparingTo("98.43");
    }

    @Test
    void minorRejectsZeroNegativeAndSubPesewa() {
        assertThatThrownBy(() -> OneWalletSupport.toMinor(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OneWalletSupport.toMinor(new BigDecimal("-5")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OneWalletSupport.toMinor(new BigDecimal("1.005")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OneWalletSupport.toMinor(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void feeOnTopFiguresFromGuide() {
        // GH\u20b5250.00 at 1.5%: customer pays 25375, merchant credited 25000.
        long requested = OneWalletSupport.toMinor(new BigDecimal("250"));
        long fee = 375L;
        assertThat(requested + fee).isEqualTo(25375L);
        assertThat(OneWalletSupport.toMajor(requested)).isEqualByComparingTo("250.00");
    }

    // ─── Status mapping ───────────────────────────────────────────────────

    @Test
    void statusMappingNeverGuessesSuccessOrFailure() {
        assertThat(OneWalletSupport.mapStatus("succeeded")).isEqualTo("succeeded");
        assertThat(OneWalletSupport.mapStatus("failed")).isEqualTo("failed");
        assertThat(OneWalletSupport.mapStatus("unknown")).isEqualTo("unknown");
        assertThat(OneWalletSupport.mapStatus("manual_review")).isEqualTo("manual_review");
        assertThat(OneWalletSupport.mapStatus("requires_action")).isEqualTo("pending");
        assertThat(OneWalletSupport.mapStatus("processing")).isEqualTo("pending");
        assertThat(OneWalletSupport.mapStatus("created")).isEqualTo("pending");
        assertThat(OneWalletSupport.mapStatus(null)).isEqualTo("pending");
        assertThat(OneWalletSupport.mapStatus("something_new")).isEqualTo("pending");
    }

    // ─── Phone / network ──────────────────────────────────────────────────

    @Test
    void ghanaPhoneNormalisation() {
        assertThat(OneWalletSupport.normaliseGhanaPhone("0244123456"))
                .isEqualTo("233244123456");
        assertThat(OneWalletSupport.normaliseGhanaPhone("+233 24 412 3456"))
                .isEqualTo("233244123456");
        assertThat(OneWalletSupport.normaliseGhanaPhone("12345")).isNull();
        assertThat(OneWalletSupport.normaliseGhanaPhone(null)).isNull();
    }

    @Test
    void networkNormalisation() {
        assertThat(OneWalletSupport.normaliseNetwork("MTN")).isEqualTo("MTN");
        assertThat(OneWalletSupport.normaliseNetwork("Vodafone")).isEqualTo("TELECEL");
        assertThat(OneWalletSupport.normaliseNetwork("AT")).isEqualTo("AIRTELTIGO");
        assertThat(OneWalletSupport.normaliseNetwork("airteltigo")).isEqualTo("AIRTELTIGO");
        assertThat(OneWalletSupport.normaliseNetwork("Glo")).isNull();
    }

    // ─── next_action: both documented shapes ──────────────────────────────

    @Test
    void guideAwaitPromptShape() {
        Map<String, Object> intent = Map.of(
                "status", "requires_action",
                "checkout_url", "https://www.onenwallet.com/checkout/pi_1?cs=cs_1",
                "next_action", Map.of(
                        "type", "await_prompt",
                        "expiresAt", "2026-08-02T12:47:00Z",
                        "ussdFallback", "*170#"));
        OneWalletSupport.NextAction next = OneWalletSupport.readNextAction(intent);
        assertThat(next.type()).isEqualTo("await_prompt");
        assertThat(next.expiresAt()).isEqualTo("2026-08-02T12:47:00Z");
        assertThat(next.ussdFallback()).isEqualTo("*170#");
        assertThat(next.promptSent()).isTrue();
        assertThat(next.checkoutUrl()).contains("/checkout/pi_1");
    }

    @Test
    void dashboardAutoPromptEmbedShape() {
        Map<String, Object> intent = Map.of(
                "status", "requires_action",
                "checkout_url", "https://www.onenwallet.com/checkout/pi_2?cs=cs_2",
                "next_action", Map.of(
                        "type", "embedded",
                        "auto_prompt", true,
                        "prompt_sent", false,
                        "embed_url", "https://www.onenwallet.com/embed.js"));
        OneWalletSupport.NextAction next = OneWalletSupport.readNextAction(intent);
        assertThat(next.type()).isEqualTo("embedded");
        assertThat(next.autoPrompt()).isTrue();
        assertThat(next.promptSent()).isFalse();
        assertThat(next.embedUrl()).endsWith("embed.js");
        assertThat(next.nextAction()).containsEntry("auto_prompt", true);
    }

    // ─── Webhook Ed25519 verification ─────────────────────────────────────

    private record Signed(String pem, String timestamp, String eventId,
                          byte[] rawBody, String signature) {
    }

    private Signed sign(String timestamp, String eventId, String body) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        KeyPair pair = generator.generateKeyPair();
        String pem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                        .encodeToString(pair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
        byte[] rawBody = body.getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update((timestamp + "." + eventId + ".").getBytes(StandardCharsets.UTF_8));
        signer.update(rawBody);
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(signer.sign());
        return new Signed(pem, timestamp, eventId, rawBody, signature);
    }

    @Test
    void webhookSignatureVerifies() throws Exception {
        Signed s = sign("1700000000", "evt_1",
                "{\"id\":\"evt_1\",\"type\":\"payment_intent.succeeded\"}");
        assertThat(OneWalletSupport.verifyWebhookSignature(
                s.pem(), s.timestamp(), s.eventId(), s.rawBody(), s.signature())).isTrue();
    }

    @Test
    void webhookTamperedBodyRejected() throws Exception {
        Signed s = sign("1700000000", "evt_1", "{\"amount\":100}");
        byte[] tampered = "{\"amount\":999999}".getBytes(StandardCharsets.UTF_8);
        assertThat(OneWalletSupport.verifyWebhookSignature(
                s.pem(), s.timestamp(), s.eventId(), tampered, s.signature())).isFalse();
    }

    @Test
    void webhookWrongEventIdRejected() throws Exception {
        Signed s = sign("1700000000", "evt_1", "{}");
        assertThat(OneWalletSupport.verifyWebhookSignature(
                s.pem(), s.timestamp(), "evt_2", s.rawBody(), s.signature())).isFalse();
    }

    @Test
    void webhookStaleTimestampRejected() {
        long now = 1_700_000_000L;
        assertThat(OneWalletSupport.timestampFresh(now - 299, now)).isTrue();
        assertThat(OneWalletSupport.timestampFresh(now - 301, now)).isFalse();
        assertThat(OneWalletSupport.timestampFresh(now + 301, now)).isFalse();
    }

    @Test
    void signatureHeaderParsing() {
        OneWalletSupport.SignatureParts parts =
                OneWalletSupport.parseSignatureHeader("kid=wk_abc123,v1=dGVzdA");
        assertThat(parts).isNotNull();
        assertThat(parts.kid()).isEqualTo("wk_abc123");
        assertThat(parts.v1()).isEqualTo("dGVzdA");
        assertThat(OneWalletSupport.parseSignatureHeader("v1=only")).isNull();
        assertThat(OneWalletSupport.parseSignatureHeader(null)).isNull();
        assertThat(OneWalletSupport.parseSignatureHeader("garbage")).isNull();
    }

    // ─── Key masking / mode ───────────────────────────────────────────────

    @Test
    void keyMaskingNeverShowsFullKey() {
        String key = "ok_live_1234567890abcdef";
        String masked = OneWalletSettingsCrypto.mask(key);
        assertThat(masked).startsWith("ok_live_").endsWith("cdef");
        assertThat(masked).doesNotContain("1234567890");
        assertThat(OneWalletSettingsCrypto.modeOf(key)).isEqualTo("live");
        assertThat(OneWalletSettingsCrypto.modeOf("ok_test_x")).isEqualTo("test");
        assertThat(OneWalletSettingsCrypto.modeOf("sk_other")).isNull();
        assertThat(OneWalletSettingsCrypto.mask(null)).isNull();
    }

    @Test
    void settingsCryptoRoundTripAndFailClosed() {
        String jwt = "a-real-jwt-secret-that-is-long-enough-123456";
        String encrypted = OneWalletSettingsCrypto.encrypt(jwt, "ok_test_secretvalue");
        assertThat(encrypted).doesNotContain("ok_test_secretvalue");
        assertThat(OneWalletSettingsCrypto.decrypt(jwt, encrypted))
                .isEqualTo("ok_test_secretvalue");
        assertThatThrownBy(() -> OneWalletSettingsCrypto.encrypt("short", "ok_test_x"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OneWalletSettingsCrypto.decrypt(
                "another-real-jwt-secret-that-is-long-enough", encrypted))
                .isInstanceOf(IllegalStateException.class);
    }
}
