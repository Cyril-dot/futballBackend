package com.speedbet.api.payment.paymulti;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Pure, dependency-free PayMultiGateway helpers — amount conversion,
 * network/phone normalisation, webhook signature verification and status
 * mapping. Kept free of Spring/JPA so the money-critical pieces can be
 * logic-tested standalone.
 */
public final class PayMultiSupport {

    /** Live MoMo ceiling: GH₵20,000 (provider rejects above with amount_too_large). */
    public static final BigDecimal MAX_AMOUNT_GHS = new BigDecimal("20000");

    /** Webhook signature timestamp tolerance: 5 minutes. */
    public static final long SIGNATURE_TOLERANCE_SECONDS = 300;

    private PayMultiSupport() {
    }

    /**
     * GHS decimal → integer pesewas (GH₵50 = 5000). Rejects null,
     * non-positive amounts and anything with more than 2 decimal places
     * (a fraction of a pesewa can never be charged exactly).
     */
    public static long toPesewas(BigDecimal amountGhs) {
        if (amountGhs == null || amountGhs.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }
        try {
            return amountGhs.movePointRight(2).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Amount must have at most 2 decimal places.");
        }
    }

    /** Integer pesewas → GHS decimal with scale 2. */
    public static BigDecimal fromPesewas(long pesewas) {
        return BigDecimal.valueOf(pesewas, 2);
    }

    /**
     * Frontend network value → PayMulti network enum
     * (mtn | telecel | airteltigo | gmoney). Accepts the contract values
     * plus common variants (MTN, TELECEL, AIRTELTIGO, AT, G-MONEY, ...).
     * Returns null when unrecognised.
     */
    public static String normaliseNetwork(String raw) {
        if (raw == null) return null;
        String n = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\-_]", "");
        return switch (n) {
            case "mtn" -> "mtn";
            case "telecel", "vodafone", "vodafoneghana", "telecelghana" -> "telecel";
            case "airteltigo", "at", "airtel", "tigo", "airteltigogh" -> "airteltigo";
            case "gmoney", "g", "gcb" -> "gmoney";
            default -> null;
        };
    }

    /**
     * Ghana phone → E.164 (+233XXXXXXXXX). Accepts 0XXXXXXXXX,
     * 233XXXXXXXXX, +233XXXXXXXXX and bare 9-digit forms, ignoring
     * spaces/dashes. Returns null when it cannot be a Ghana number.
     */
    public static String normaliseGhanaPhone(String raw) {
        if (raw == null) return null;
        String digits = raw.replaceAll("[^\\d]", "");
        String national;
        if (digits.length() == 12 && digits.startsWith("233")) {
            national = digits.substring(3);
        } else if (digits.length() == 10 && digits.startsWith("0")) {
            national = digits.substring(1);
        } else if (digits.length() == 9 && !digits.startsWith("0")) {
            national = digits;
        } else {
            return null;
        }
        if (national.length() != 9 || national.startsWith("0")) return null;
        return "+233" + national;
    }

    /**
     * Verify a PayMulti-Signature header ("t=<epoch>,v1=<hex>") against the
     * RAW request body: v1 must equal hex HMAC-SHA256 of
     * "${t}.${rawBody}" keyed with the webhook secret, compared in
     * constant time, and t must be within 5 minutes of now (older = replay,
     * rejected). The t string is used exactly as received in the signed
     * payload. Fail closed on any malformed input or blank secret.
     */
    public static boolean verifySignature(String webhookSecret, String header,
                                          byte[] rawBody, long nowEpochSeconds) {
        try {
            if (webhookSecret == null || webhookSecret.isBlank()
                    || header == null || header.isBlank() || rawBody == null) {
                return false;
            }
            String t = null, v1 = null;
            for (String part : header.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length != 2) continue;
                if ("t".equals(kv[0].trim())) t = kv[1].trim();
                else if ("v1".equals(kv[0].trim())) v1 = kv[1].trim();
            }
            if (t == null || v1 == null || v1.isBlank()) return false;

            long timestamp;
            try {
                timestamp = Long.parseLong(t);
            } catch (NumberFormatException e) {
                return false;
            }
            if (Math.abs(nowEpochSeconds - timestamp) > SIGNATURE_TOLERANCE_SECONDS) {
                return false;
            }

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            String expected = HexFormat.of().formatHex(mac.doFinal());

            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    v1.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Provider payment status → contract status
     * (pending | processing | succeeded | failed).
     * requires_payment_method reads as pending; canceled / refunded /
     * reversed read as failed (the failure code carries the detail).
     * Unknown values read as processing — never as succeeded.
     */
    public static String mapStatus(String providerStatus) {
        if (providerStatus == null) return "processing";
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "requires_payment_method", "pending", "created" -> "pending";
            case "processing" -> "processing";
            case "succeeded", "success", "completed" -> "succeeded";
            case "failed", "canceled", "cancelled", "refunded", "reversed" -> "failed";
            default -> "processing";
        };
    }

    /** True for provider statuses after which no credit may happen unless a late success follows. */
    public static boolean isFailureStatus(String providerStatus) {
        if (providerStatus == null) return false;
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "failed", "canceled", "cancelled", "refunded", "reversed" -> true;
            default -> false;
        };
    }
}
