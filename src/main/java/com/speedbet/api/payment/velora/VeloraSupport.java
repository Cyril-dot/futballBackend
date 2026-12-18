package com.speedbet.api.payment.velora;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Pure, dependency-free Velora helpers — amount formatting/parsing,
 * Ghana phone normalisation, callback signature verification and status
 * mapping. Kept free of Spring/JPA so the money-critical pieces can be
 * logic-tested standalone.
 */
public final class VeloraSupport {

    /** Live MoMo ceiling: GH₵20,000, same cap the other Ghana MoMo rails enforce. */
    public static final BigDecimal MAX_AMOUNT_GHS = new BigDecimal("20000");

    private VeloraSupport() {
    }

    /**
     * GHS amount → Velora wire form ("10.00"). Rejects null, non-positive
     * amounts and anything with more than 2 decimal places (a fraction of
     * a pesewa can never be charged exactly).
     */
    public static String formatAmount(BigDecimal amountGhs) {
        return exactAmount(amountGhs).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    /** Amount validated to at most 2 decimal places, scale normalised to 2. */
    public static BigDecimal exactAmount(BigDecimal amountGhs) {
        if (amountGhs == null || amountGhs.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }
        try {
            return amountGhs.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Amount must have at most 2 decimal places.");
        }
    }

    /**
     * Provider amount (JSON string "10.00" or number) → BigDecimal, or
     * null when absent/unparseable. Never rounds: a value that is not an
     * exact pesewa amount reads as null and therefore never matches.
     */
    public static BigDecimal parseProviderAmount(Object raw) {
        if (raw == null) return null;
        try {
            BigDecimal value = new BigDecimal(raw.toString().trim());
            return value.setScale(2, RoundingMode.UNNECESSARY);
        } catch (Exception e) {
            return null;
        }
    }

    /** True only when the provider amount is present and exactly equals the recorded amount. */
    public static boolean amountMatches(Object providerAmount, BigDecimal recordedAmountGhs) {
        BigDecimal parsed = parseProviderAmount(providerAmount);
        return parsed != null && recordedAmountGhs != null
                && parsed.compareTo(recordedAmountGhs) == 0;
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
     * Verify the X-AlphaPay-Signature callback header against the RAW
     * request body: the header must equal hex HMAC-SHA256(rawBody) keyed
     * with the merchant secret, compared in constant time. An optional
     * "sha256=" prefix is tolerated. Fail closed on any malformed input
     * or blank secret.
     */
    public static boolean verifySignature(String secret, String header, byte[] rawBody) {
        try {
            if (secret == null || secret.isBlank()
                    || header == null || header.isBlank() || rawBody == null) {
                return false;
            }
            String provided = header.trim().toLowerCase(Locale.ROOT);
            if (provided.startsWith("sha256=")) provided = provided.substring("sha256=".length());
            if (provided.isBlank()) return false;

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = HexFormat.of().formatHex(mac.doFinal(rawBody));

            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    provided.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Provider status → contract status (pending | success | failed).
     * otp_required (the initialize response) reads as pending. Unknown
     * values read as pending — never as success.
     */
    public static String mapStatus(String providerStatus) {
        if (providerStatus == null) return "pending";
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "success", "successful", "succeeded", "completed", "complete", "paid", "approved", "confirmed" -> "success";
            case "failed", "failure", "canceled", "cancelled", "declined", "expired", "rejected", "reversed" -> "failed";
            default -> "pending";
        };
    }
}
