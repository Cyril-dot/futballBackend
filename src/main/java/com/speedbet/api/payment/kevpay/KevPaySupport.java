package com.speedbet.api.payment.kevpay;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure, dependency-free kevPay helpers — pesewa amount handling,
 * Ghana phone/network handling, webhook signature verification and
 * status mapping. Kept free of Spring/JPA so the money-critical
 * pieces can be logic-tested standalone.
 *
 * kevPay amounts are integer pesewas (GHS 50.00 = 5000), GHS only.
 * API reference: kevpay-api-reference.md (uploaded 30 Dec 2026).
 */
public final class KevPaySupport {

    /** Live MoMo ceiling: GHS 20,000, same cap the other Ghana MoMo rails enforce. */
    public static final BigDecimal MAX_AMOUNT_GHS = new BigDecimal("20000");
    /** Minimum charge floor: GHS 1.00 (platform minimum may be higher). */
    public static final BigDecimal MIN_AMOUNT_GHS = new BigDecimal("1.00");

    /** kevPay network names, exactly as documented. */
    public static final String NETWORK_MTN = "MTN";
    public static final String NETWORK_TELECEL = "Telecel";
    public static final String NETWORK_AT = "AirtelTigo";

    private static final Set<String> MTN_PREFIXES = Set.of("024", "025", "053", "054", "055", "059");
    private static final Set<String> TELECEL_PREFIXES = Set.of("020", "050");
    private static final Set<String> AT_PREFIXES = Set.of("026", "027", "056", "057");

    private KevPaySupport() {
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

    /** Decimal GHS -> integer pesewas for the kevPay API. Exact, never rounds. */
    public static long toPesewas(BigDecimal amountGhs) {
        return exactAmount(amountGhs).movePointRight(2).longValueExact();
    }

    /**
     * Provider pesewa amount (JSON number or string) -> BigDecimal GHS
     * at scale 2, or null when absent/unparseable/not a whole number
     * of pesewas. Never rounds.
     */
    public static BigDecimal pesewasToGhs(Object raw) {
        if (raw == null) return null;
        try {
            BigDecimal pesewas = new BigDecimal(raw.toString().trim())
                    .setScale(0, RoundingMode.UNNECESSARY);
            return pesewas.movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
        } catch (Exception e) {
            return null;
        }
    }

    /** True only when the provider pesewa amount is present and exactly equals the recorded GHS. */
    public static boolean amountMatchesPesewas(Object providerPesewas, BigDecimal recordedGhs) {
        BigDecimal parsed = pesewasToGhs(providerPesewas);
        return parsed != null && recordedGhs != null
                && parsed.compareTo(recordedGhs) == 0;
    }

    /**
     * True when a provider amount equals the recorded GHS either as
     * integer pesewas (create/webhook) or as decimal GHS (checkout
     * receipt amounts are documented in GHS units).
     * Exact either way, never rounds.
     */
    public static boolean amountMatchesAny(Object providerAmount, BigDecimal recordedGhs) {
        if (amountMatchesPesewas(providerAmount, recordedGhs)) return true;
        if (providerAmount == null || recordedGhs == null) return false;
        try {
            return new BigDecimal(providerAmount.toString().trim())
                    .setScale(2, RoundingMode.UNNECESSARY)
                    .compareTo(recordedGhs) == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Ghana phone -> local 0XXXXXXXXX form (the form kevPay examples
     * use). Accepts 0XXXXXXXXX, 233XXXXXXXXX, +233XXXXXXXXX and bare
     * 9-digit forms. Returns null when it cannot be a Ghana number.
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
        return "0" + national;
    }

    /** Frontend network value -> kevPay network (MTN | Telecel | AirtelTigo). */
    public static String normaliseNetwork(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s_-]", "")) {
            case "MTN" -> NETWORK_MTN;
            case "TELECEL", "VODAFONE", "VODA" -> NETWORK_TELECEL;
            case "AT", "AIRTELTIGO", "AIRTEL", "TIGO" -> NETWORK_AT;
            default -> null;
        };
    }

    /** True when a non-blank frontend network value is not a known network/alias. */
    public static boolean networkInvalid(String raw) {
        return raw != null && !raw.isBlank() && normaliseNetwork(raw) == null;
    }

    /** Network from a local Ghana phone's prefix, or null when unknown. */
    public static String networkForPhone(String localPhone) {
        if (localPhone == null || localPhone.length() != 10 || !localPhone.startsWith("0")) {
            return null;
        }
        String prefix = localPhone.substring(0, 3);
        if (MTN_PREFIXES.contains(prefix)) return NETWORK_MTN;
        if (TELECEL_PREFIXES.contains(prefix)) return NETWORK_TELECEL;
        if (AT_PREFIXES.contains(prefix)) return NETWORK_AT;
        return null;
    }

    /**
     * Verify the X-KevPay-Signature webhook header
     * ("t=<unix seconds>,v1=<hex>") against the RAW request body:
     * v1 must equal hex HMAC-SHA256("{t}.{rawBody}") keyed with the
     * webhook signing secret, the timestamp must be within five
     * minutes, and the compare is constant-time. Fail closed on any
     * malformed input or blank secret.
     */
    public static boolean verifySignature(String secret, String header, byte[] rawBody) {
        try {
            if (secret == null || secret.isBlank()
                    || header == null || header.isBlank() || rawBody == null) {
                return false;
            }
            String timestamp = null;
            String provided = null;
            for (String part : header.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length != 2) continue;
                if ("t".equals(kv[0].trim())) timestamp = kv[1].trim();
                if ("v1".equals(kv[0].trim())) provided = kv[1].trim().toLowerCase(Locale.ROOT);
            }
            if (timestamp == null || timestamp.isBlank()
                    || provided == null || provided.isBlank()) {
                return false;
            }
            long age = Math.abs(System.currentTimeMillis() / 1000L
                    - Long.parseLong(timestamp));
            if (age > 300) return false;

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            String expected = HexFormat.of().formatHex(mac.doFinal(rawBody));

            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    provided.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Provider status -> contract status (pending | success | failed).
     * kevPay: created | requires_action | processing | unknown |
     * succeeded | failed. "unknown" and "processing" are PENDING,
     * never failed — the money may still land and we never re-charge.
     */
    public static String mapStatus(String providerStatus) {
        if (providerStatus == null) return "pending";
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "succeeded", "success", "successful", "completed", "paid" -> "success";
            case "failed", "failure", "canceled", "cancelled", "declined", "expired", "rejected" -> "failed";
            default -> "pending";
        };
    }

    /**
     * next_action from a kevPay body: the docs carry it as an object
     * {type: "await_prompt" | "submit_otp" | "none"}; a bare string is
     * tolerated. Returns the type lower-cased, or null.
     */
    public static String nextActionType(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Map<?, ?> m) {
            Object type = m.get("type");
            return type == null ? null : type.toString().trim().toLowerCase(Locale.ROOT);
        }
        String value = raw.toString().trim().toLowerCase(Locale.ROOT);
        return value.isBlank() ? null : value;
    }
}
