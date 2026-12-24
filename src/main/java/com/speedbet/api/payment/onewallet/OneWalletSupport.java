package com.speedbet.api.payment.onewallet;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure One Wallet helpers (unit-tested, no Spring, no I/O): minor-unit
 * conversion, provider-status mapping, next_action reading (both the
 * guide shapes and the dashboard auto_prompt/embed shape), phone and
 * network normalisation, and Ed25519 webhook signature verification.
 *
 * Money is integer minor units end to end (pesewas/kobo) — never
 * floating point. The customer fee is charged ON TOP of the requested
 * amount; the wallet is credited the confirmed merchant_amount.
 */
public final class OneWalletSupport {

    private OneWalletSupport() {
    }

    /** Single-payment caps from the guide (requested amount, major units). */
    public static final BigDecimal MAX_GHS = new BigDecimal("5000");
    public static final BigDecimal MAX_NGN = new BigDecimal("6800000");

    /** Webhook replay window: reject deliveries signed more than 300s from now. */
    public static final long WEBHOOK_TOLERANCE_SECONDS = 300;

    // ─── Amounts ──────────────────────────────────────────────────────────

    /**
     * Major units (what the customer typed) to integer minor units.
     * Rejects null, non-positive, and anything with more than 2 decimal
     * places — the provider rejects decimals/strings in minor units,
     * so an amount that cannot be represented exactly never starts.
     */
    public static long toMinor(BigDecimal major) {
        if (major == null) throw new IllegalArgumentException("Enter an amount.");
        if (major.signum() <= 0) throw new IllegalArgumentException("Enter an amount above zero.");
        try {
            return major.movePointRight(2).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Enter an amount with at most 2 decimal places.");
        }
    }

    /** Integer minor units back to major units at scale 2 (the wallet credit amount). */
    public static BigDecimal toMajor(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
    }

    /** Long value of a provider JSON number (Integer/Long/Double/String), else null. */
    public static Long longOrNull(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            try {
                return new BigDecimal(n.toString()).longValueExact();
            } catch (ArithmeticException e) {
                return null;
            }
        }
        try {
            return Long.parseLong(raw.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    // ─── Status mapping ───────────────────────────────────────────────────

    /**
     * Provider status to contract status:
     * succeeded | failed | unknown | manual_review | pending
     * (created / requires_action / processing and anything unrecognised
     * read as pending — never as success, never as failure).
     */
    public static String mapStatus(String providerStatus) {
        if (providerStatus == null) return "pending";
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "succeeded", "success", "paid" -> "succeeded";
            case "failed", "failure", "declined", "expired", "cancelled", "canceled" -> "failed";
            case "unknown" -> "unknown";
            case "manual_review" -> "manual_review";
            default -> "pending";
        };
    }

    // ─── Phone / network ──────────────────────────────────────────────────

    /**
     * Ghana phone to the 233XXXXXXXXX form the API accepts, or null
     * when it is not a plausible Ghana number. Accepts 0244123456,
     * +233244123456, 233244123456 and spaced/dashed variants.
     */
    public static String normaliseGhanaPhone(String raw) {
        if (raw == null) return null;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.startsWith("233") && digits.length() == 12) return digits;
        if (digits.startsWith("0") && digits.length() == 10) return "233" + digits.substring(1);
        if (digits.length() == 9) return "233" + digits;
        return null;
    }

    /**
     * Network to the API enum MTN | TELECEL | AIRTELTIGO, or null.
     * Accepts the names customers/frontends actually send (Vodafone is
     * Telecel's old name; AT is AirtelTigo's short name).
     */
    public static String normaliseNetwork(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "")) {
            case "MTN" -> "MTN";
            case "TELECEL", "VODAFONE", "VODA" -> "TELECEL";
            case "AIRTELTIGO", "AT", "AIRTEL", "TIGO" -> "AIRTELTIGO";
            default -> null;
        };
    }

    // ─── next_action (both documented shapes) ─────────────────────────────

    /**
     * The next-step fields the frontend needs, read from a create /
     * authorize response. Handles the guide shape
     * (next_action.type = await_prompt | submit_otp | embedded | modal
     * | redirect | virtual_account, with expiresAt / ussdFallback) AND
     * the dashboard shape for next-day accounts (auto_prompt +
     * embed.js confirmation in a hidden frame, checkout_url as the
     * never-shown fallback). Unknown extra fields are passed through
     * untouched in {@code nextAction} so a new provider field reaches
     * the frontend without a backend change.
     */
    public record NextAction(
            String type,
            String checkoutUrl,
            String expiresAt,
            String ussdFallback,
            Boolean autoPrompt,
            Boolean promptSent,
            String embedUrl,
            Map<String, Object> nextAction) {
    }

    @SuppressWarnings("unchecked")
    public static NextAction readNextAction(Map<String, Object> intent) {
        Map<String, Object> na = null;
        Object rawNa = intent == null ? null : intent.get("next_action");
        if (rawNa instanceof Map) na = (Map<String, Object>) rawNa;

        String type = firstNonBlank(str(na, "type"), str(intent, "next_action_type"));
        String checkoutUrl = firstNonBlank(
                str(intent, "checkout_url"), str(na, "checkout_url"), str(na, "url"));
        String expiresAt = firstNonBlank(
                str(na, "expiresAt"), str(na, "expires_at"), str(intent, "expires_at"));
        String ussdFallback = firstNonBlank(
                str(na, "ussdFallback"), str(na, "ussd_fallback"));
        Boolean autoPrompt = firstNonNull(
                bool(na, "auto_prompt"), bool(na, "autoPrompt"),
                bool(intent, "auto_prompt"), bool(intent, "autoPrompt"));
        Boolean promptSent = firstNonNull(
                bool(na, "prompt_sent"), bool(na, "promptSent"),
                bool(intent, "prompt_sent"), bool(intent, "promptSent"));
        if (promptSent == null && ("await_prompt".equals(type) || "submit_otp".equals(type))) {
            promptSent = Boolean.TRUE;
        }
        String embedUrl = firstNonBlank(
                str(na, "embed_url"), str(na, "embedUrl"),
                str(na, "embed_js"), str(na, "embedJs"),
                str(intent, "embed_url"), str(intent, "embed_js"));
        return new NextAction(type, checkoutUrl, expiresAt, ussdFallback,
                autoPrompt, promptSent, embedUrl,
                na == null ? null : new LinkedHashMap<>(na));
    }

    // ─── Webhook signature (Ed25519, no shared secret) ────────────────────

    /** Parsed x-onewallet-signature header: kid + base64url v1 signature. */
    public record SignatureParts(String kid, String v1) {
    }

    /** Parse "kid=wk_...,v1=<base64url>", or null when malformed. */
    public static SignatureParts parseSignatureHeader(String header) {
        if (header == null || header.isBlank()) return null;
        String kid = null;
        String v1 = null;
        for (String piece : header.split(",")) {
            int eq = piece.indexOf('=');
            if (eq <= 0) continue;
            String name = piece.substring(0, eq).trim();
            String value = piece.substring(eq + 1).trim();
            if ("kid".equals(name)) kid = value;
            if ("v1".equals(name)) v1 = value;
        }
        if (kid == null || kid.isBlank() || v1 == null || v1.isBlank()) return null;
        return new SignatureParts(kid, v1);
    }

    /** True when the signed timestamp is within the replay window of now. */
    public static boolean timestampFresh(long timestampSeconds, long nowSeconds) {
        return Math.abs(nowSeconds - timestampSeconds) <= WEBHOOK_TOLERANCE_SECONDS;
    }

    /**
     * Verify an Ed25519 webhook signature over exactly
     * "&lt;timestamp&gt;.&lt;eventId&gt;.&lt;rawBody&gt;" against the
     * published SPKI PEM public key for the delivery's kid. The raw
     * body bytes are used as received — never parse and re-serialise
     * first. Any malformed input verifies false; this never throws.
     */
    public static boolean verifyWebhookSignature(
            String publicKeyPem, String timestamp, String eventId,
            byte[] rawBody, String base64UrlSignature) {
        if (publicKeyPem == null || timestamp == null || eventId == null
                || rawBody == null || base64UrlSignature == null) {
            return false;
        }
        try {
            String pemBody = publicKeyPem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(pemBody);
            PublicKey key = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(der));
            byte[] signatureBytes = Base64.getUrlDecoder().decode(base64UrlSignature);
            byte[] prefix = (timestamp + "." + eventId + ".").getBytes(StandardCharsets.UTF_8);
            byte[] signed = new byte[prefix.length + rawBody.length];
            System.arraycopy(prefix, 0, signed, 0, prefix.length);
            System.arraycopy(rawBody, 0, signed, prefix.length, rawBody.length);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(signed);
            return verifier.verify(signatureBytes);
        } catch (Exception e) {
            return false;
        }
    }

    // ─── Small map readers ────────────────────────────────────────────────

    public static String str(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        if (value == null) return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    public static Boolean bool(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        if (value instanceof Boolean b) return b;
        if (value == null) return null;
        String text = value.toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(text)) return Boolean.TRUE;
        if ("false".equals(text)) return Boolean.FALSE;
        return null;
    }

    @SafeVarargs
    public static <T> T firstNonNull(T... values) {
        for (T value : values) {
            if (value != null) return value;
        }
        return null;
    }

    public static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }
}
