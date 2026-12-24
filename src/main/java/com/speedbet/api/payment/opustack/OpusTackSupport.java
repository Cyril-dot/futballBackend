package com.speedbet.api.payment.opustack;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * Pure, dependency-free OpusTack Pay helpers — pesewa amount conversion,
 * Ghana phone/network handling, webhook signature verification and
 * status mapping. Kept free of Spring/JPA so the money-critical pieces
 * can be logic-tested standalone.
 *
 * OpusTack amounts are integer pesewas (min 100 = GHS 1.00), GHS only.
 */
public final class OpusTackSupport {

    /** Live MoMo ceiling: GHS 20,000, same cap the other Ghana MoMo rails enforce. */
    public static final BigDecimal MAX_AMOUNT_GHS = new BigDecimal("20000");
    /** Provider minimum charge: 100 pesewas. */
    public static final long MIN_AMOUNT_PESEWAS = 100L;

    public static final String NETWORK_MTN = "MTN";
    public static final String NETWORK_TELECEL = "TELECEL";
    public static final String NETWORK_AT = "AT";

    private static final Set<String> MTN_PREFIXES = Set.of("024", "025", "053", "054", "055", "059");
    private static final Set<String> TELECEL_PREFIXES = Set.of("020", "050");
    private static final Set<String> AT_PREFIXES = Set.of("026", "027", "056", "057");

    private OpusTackSupport() {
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

    /** GHS amount -> integer pesewas for the wire. Exact, never rounds. */
    public static long toPesewas(BigDecimal amountGhs) {
        return exactAmount(amountGhs).movePointRight(2).longValueExact();
    }

    /**
     * Provider amount (integer pesewas, JSON number or string) -> Long,
     * or null when absent/unparseable/not a whole number of pesewas.
     * Never rounds: a fractional value reads as null and never matches.
     */
    public static Long parseProviderPesewas(Object raw) {
        if (raw == null) return null;
        try {
            BigDecimal value = new BigDecimal(raw.toString().trim());
            return value.setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    /** True only when the provider pesewa amount is present and exactly equals the recorded one. */
    public static boolean amountMatches(Object providerAmount, long recordedPesewas) {
        Long parsed = parseProviderPesewas(providerAmount);
        return parsed != null && parsed == recordedPesewas;
    }

    /**
     * Ghana phone -> E.164 (+233XXXXXXXXX). Accepts 0XXXXXXXXX,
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
     * Frontend network value -> provider network (MTN | TELECEL | AT).
     * Null/blank in, null out (caller auto-detects from the phone).
     * Common aliases map to the provider name; anything else is null
     * only when blank — an unrecognised non-blank value also returns
     * null, so callers must distinguish blank from invalid.
     */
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

    /**
     * Network from an E.164 Ghana phone's prefix, or null when the
     * prefix is not a known MTN/Telecel/AT range (ported numbers can
     * differ — an explicit frontend network always wins over this).
     */
    public static String networkForPhone(String e164Phone) {
        if (e164Phone == null || !e164Phone.startsWith("+233") || e164Phone.length() != 13) {
            return null;
        }
        String prefix = "0" + e164Phone.substring(4, 6);
        if (MTN_PREFIXES.contains(prefix)) return NETWORK_MTN;
        if (TELECEL_PREFIXES.contains(prefix)) return NETWORK_TELECEL;
        if (AT_PREFIXES.contains(prefix)) return NETWORK_AT;
        return null;
    }

    /**
     * Charge email: the account email when present, else a synthetic
     * <phone digits>@crownbet.local (CrownBet accounts are phone-only).
     */
    public static String chargeEmail(String accountEmail, String e164Phone) {
        if (accountEmail != null && !accountEmail.isBlank()) return accountEmail.trim();
        String digits = e164Phone == null ? "" : e164Phone.replaceAll("[^\\d]", "");
        return digits + "@crownbet.local";
    }

    /**
     * Verify the x-opustack-signature webhook header against the RAW
     * request body: the header must equal hex HMAC-SHA512(rawBody)
     * keyed with the merchant secret, compared in constant time. An
     * optional "sha512=" prefix is tolerated. Fail closed on any
     * malformed input or blank secret.
     */
    public static boolean verifySignature(String secret, String header, byte[] rawBody) {
        try {
            if (secret == null || secret.isBlank()
                    || header == null || header.isBlank() || rawBody == null) {
                return false;
            }
            String provided = header.trim().toLowerCase(Locale.ROOT);
            if (provided.startsWith("sha512=")) provided = provided.substring("sha512=".length());
            if (provided.isBlank()) return false;

            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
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
     * Verify statuses are pending | success | failed | reversed;
     * reversed reads as failed (never credited from it). Unknown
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

    /**
     * Provider next_action -> contract nextAction, verbatim when it is
     * a known step (approve_prompt | submit_otp), else null.
     */
    public static String mapNextAction(String providerNextAction) {
        if (providerNextAction == null) return null;
        String value = providerNextAction.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "approve_prompt", "submit_otp" -> value;
            default -> null;
        };
    }
}
