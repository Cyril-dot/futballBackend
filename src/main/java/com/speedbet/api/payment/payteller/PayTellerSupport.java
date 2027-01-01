package com.speedbet.api.payment.payteller;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure, dependency-free PayTeller helpers — amount handling, Ghana
 * phone/network mapping, direct-quote parsing, private direct-URL
 * validation, webhook signature verification, status mapping and
 * user-side message scrubbing. Kept free of Spring/JPA so the
 * money-critical pieces can be logic-tested standalone.
 *
 * PayTeller direct MoMo (Ghana, GHS only): a payment is created with
 * checkout_mode "direct" and a decimal-string amount ("50.00"); the
 * response carries private direct status/pay/sms URLs instead of a
 * checkout link. The status URL returns a momo_quote whose money
 * fields are pesewas (divide by 100). The pay URL is POSTed exactly
 * once, after the customer confirms principal + provider fee + total
 * on our page, with fee_authorization echoing the quote policy and
 * total. No hosted page, no redirect, no provider name user-side.
 *
 * Money rule: the wallet is credited EXACTLY the requested GHS
 * amount on verified success — never any merchant-net figure. The
 * customer provider fee sits on top in the quote total and is shown
 * before confirming.
 */
public final class PayTellerSupport {

    /** Live MoMo ceiling: GHS 20,000, same cap the other Ghana MoMo rails enforce. */
    public static final BigDecimal MAX_AMOUNT_GHS = new BigDecimal("20000");
    /** Minimum charge floor: GHS 1.00 (platform minimum may be higher). */
    public static final BigDecimal MIN_AMOUNT_GHS = new BigDecimal("1.00");

    /** Direct pay methods, exactly as documented. */
    public static final String METHOD_MTN = "mtn";
    public static final String METHOD_TELECEL = "telecel";
    public static final String METHOD_AT = "at";

    /** Clean user-side message for merchant-account-limit / unavailable rails. */
    public static final String UNAVAILABLE_MESSAGE =
            "Deposits are temporarily unavailable. Please try again later.";

    private static final Set<String> MTN_PREFIXES = Set.of("024", "025", "053", "054", "055", "059");
    private static final Set<String> TELECEL_PREFIXES = Set.of("020", "050");
    private static final Set<String> AT_PREFIXES = Set.of("026", "027", "056", "057");

    /**
     * Merchant-account-limit errors are instructions for US, not the
     * bettor (e.g. HTTP 423 "GHS 10,000 receiving limit. Complete face
     * verification in Withdrawals to continue."). Those become the
     * clean temporary-unavailable message; the provider wording is
     * logged server-side only.
     */
    private static final Pattern MERCHANT_LIMIT_PATTERN = Pattern.compile(
            "receiving limit|face verification"
                    + "|account (?:is )?(?:locked|limited|suspended)"
                    + "|merchant (?:account )?(?:limit|locked|suspended)"
                    + "|complete (?:your )?(?:verification|kyc) to (?:continue|receive)",
            Pattern.CASE_INSENSITIVE);

    /** Credential / reachability failures are ours to fix, never shown raw. */
    private static final Pattern UNAVAILABLE_PATTERN = Pattern.compile(
            "credentials are not configured|unable to reach",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PROVIDER_NAME_PATTERN =
            Pattern.compile("paytell+er", Pattern.CASE_INSENSITIVE);

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private PayTellerSupport() {
    }

    // ─── Amounts ──────────────────────────────────────────────────────────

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
     * GHS as a decimal string with exactly 2 places ("50.00") — the
     * only amount form the create-payment and fee_authorization calls
     * accept. Exact, never rounds.
     */
    public static String amountString(BigDecimal amountGhs) {
        return exactAmount(amountGhs).toPlainString();
    }

    /**
     * Provider decimal amount (JSON string "50.00" or number) ->
     * BigDecimal GHS at scale 2, or null when absent/unparseable/not
     * exact to the pesewa. Never rounds.
     */
    public static BigDecimal decimalAmount(Object raw) {
        if (raw == null) return null;
        try {
            return new BigDecimal(raw.toString().trim())
                    .setScale(2, RoundingMode.UNNECESSARY);
        } catch (Exception e) {
            return null;
        }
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

    /** True only when the provider decimal amount is present and exactly equals the recorded GHS. */
    public static boolean amountMatches(Object providerAmount, BigDecimal recordedGhs) {
        BigDecimal parsed = decimalAmount(providerAmount);
        return parsed != null && recordedGhs != null
                && parsed.compareTo(recordedGhs) == 0;
    }

    // ─── Phone / network ──────────────────────────────────────────────────

    /**
     * Ghana phone -> local 0XXXXXXXXX form (the form the direct pay
     * call takes). Accepts 0XXXXXXXXX, 233XXXXXXXXX, +233XXXXXXXXX and
     * bare 9-digit forms. Returns null when it cannot be a Ghana number.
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

    /** Frontend network value -> direct pay method (mtn | telecel | at). */
    public static String mapDirectMethod(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s_-]", "")) {
            case "MTN" -> METHOD_MTN;
            case "TELECEL", "VODAFONE", "VODA" -> METHOD_TELECEL;
            case "AT", "AIRTELTIGO", "AIRTEL", "TIGO" -> METHOD_AT;
            default -> null;
        };
    }

    /** True when a non-blank frontend network value is not a known network/alias. */
    public static boolean networkInvalid(String raw) {
        return raw != null && !raw.isBlank() && mapDirectMethod(raw) == null;
    }

    /** Direct pay method from a local Ghana phone's prefix, or null when unknown. */
    public static String methodForPhone(String localPhone) {
        if (localPhone == null || localPhone.length() != 10 || !localPhone.startsWith("0")) {
            return null;
        }
        String prefix = localPhone.substring(0, 3);
        if (MTN_PREFIXES.contains(prefix)) return METHOD_MTN;
        if (TELECEL_PREFIXES.contains(prefix)) return METHOD_TELECEL;
        if (AT_PREFIXES.contains(prefix)) return METHOD_AT;
        return null;
    }

    /** True for a syntactically valid customer email. */
    public static boolean validEmail(String raw) {
        return raw != null && EMAIL_PATTERN.matcher(raw.trim()).matches();
    }

    // ─── Direct quote ─────────────────────────────────────────────────────

    /**
     * The quote the customer approves, parsed from a direct-status
     * body. Money fields arrive in pesewas and are exposed here as
     * exact GHS. {@code policy} is the raw provider value (string,
     * number or object) echoed back verbatim in fee_authorization.
     * {@code networks} is the lower-cased paymentNetworks list, or
     * null when the provider sent none. {@code codeRequired} is the
     * moolre_code_required flag (an SMS code step is waiting).
     */
    public record Quote(
            boolean available,
            String status,
            List<String> networks,
            BigDecimal principal,
            BigDecimal providerFee,
            BigDecimal total,
            Object policy,
            boolean codeRequired) {
    }

    /** Direct status body -> {@link Quote}. Tolerates a {data: {...}} envelope. */
    @SuppressWarnings("unchecked")
    public static Quote parseQuote(Map<String, Object> body) {
        Map<String, Object> data = body == null ? Map.of() : body;
        if (data.get("data") instanceof Map<?, ?> nested) {
            data = (Map<String, Object>) nested;
        }
        Map<String, Object> quote = Map.of();
        for (String key : new String[]{"momo_quote", "momoQuote", "quote"}) {
            if (data.get(key) instanceof Map<?, ?> m) {
                quote = (Map<String, Object>) m;
                break;
            }
        }

        BigDecimal principal = pesewasToGhs(quote.get("principal"));
        BigDecimal providerFee = pesewasToGhs(firstNonNull(
                quote.get("providerFee"), quote.get("provider_fee"), quote.get("fee")));
        BigDecimal total = pesewasToGhs(quote.get("total"));
        if (providerFee == null && principal != null && total != null) {
            providerFee = total.subtract(principal).setScale(2, RoundingMode.UNNECESSARY);
        }
        if (total == null && principal != null && providerFee != null) {
            total = principal.add(providerFee).setScale(2, RoundingMode.UNNECESSARY);
        } else if (total == null) {
            total = principal;
        }

        List<String> networks = null;
        if (data.get("paymentNetworks") instanceof List<?> list) {
            networks = new ArrayList<>();
            for (Object entry : list) {
                if (entry != null && !entry.toString().isBlank()) {
                    networks.add(entry.toString().trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        Object policy = firstNonNull(quote.get("policy"), data.get("policy"));
        boolean codeRequired = truthy(data.get("moolre_code_required"))
                || truthy(data.get("moolreCodeRequired"));
        String status = data.get("status") == null ? null
                : data.get("status").toString().trim().toLowerCase(Locale.ROOT);

        return new Quote(
                !Boolean.FALSE.equals(data.get("available")),
                status == null || status.isBlank() ? null : status,
                networks, principal, providerFee, total, policy, codeRequired);
    }

    private static boolean truthy(Object raw) {
        return Boolean.TRUE.equals(raw)
                || (raw != null && "true".equalsIgnoreCase(raw.toString().trim()));
    }

    // ─── Private direct URLs ──────────────────────────────────────────────

    /**
     * Private direct URLs are payment-specific capabilities. Only ever
     * call them server-side, only over HTTPS to the provider host
     * (paytelller.com or a subdomain), never log them and never send
     * them to the browser. Returns the URL unchanged when valid;
     * throws IllegalArgumentException otherwise (the message carries
     * no URL).
     */
    public static String assertDirectUrl(String url) {
        URI parsed;
        try {
            parsed = new URI(url == null ? "" : url.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("Payment session is unavailable");
        }
        String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(parsed.getScheme())
                || !(host.equals("paytelller.com") || host.endsWith(".paytelller.com"))) {
            throw new IllegalArgumentException("Payment session is unavailable");
        }
        return parsed.toString();
    }

    /** True when {@link #assertDirectUrl} accepts the URL. */
    public static boolean directUrlValid(String url) {
        try {
            assertDirectUrl(url);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ─── Webhook signature ────────────────────────────────────────────────

    /**
     * Verify the X-Payteller-Signature webhook header
     * ("t=&lt;unix seconds&gt;,v1=&lt;hex&gt;") against the RAW request
     * body: v1 must equal hex HMAC-SHA256("{t}.{rawBody}") keyed with
     * the webhook signing secret, the timestamp must be within five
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

    // ─── Status mapping ───────────────────────────────────────────────────

    /**
     * Provider status, normalised: the verify endpoint reports
     * "success" where the reference endpoint and webhooks report
     * "successful" — both become "successful".
     */
    public static String normaliseStatus(String providerStatus) {
        if (providerStatus == null) return null;
        String value = providerStatus.trim().toLowerCase(Locale.ROOT);
        if (value.isBlank()) return null;
        return "success".equals(value) ? "successful" : value;
    }

    /** True only on a normalised successful provider status. */
    public static boolean isSuccessfulStatus(String providerStatus) {
        return "successful".equals(normaliseStatus(providerStatus));
    }

    /**
     * Provider status -> contract status (pending | success | failed).
     * Anything unrecognised (pending, processing, ...) is PENDING,
     * never failed — the money may still land and we never re-charge.
     */
    public static String mapStatus(String providerStatus) {
        String value = normaliseStatus(providerStatus);
        if (value == null) return "pending";
        return switch (value) {
            case "successful", "completed", "paid" -> "success";
            case "failed", "failure", "canceled", "cancelled",
                    "declined", "expired", "rejected" -> "failed";
            default -> "pending";
        };
    }

    // ─── User-side message scrubbing ──────────────────────────────────────

    /** True when the provider answer is a merchant-account-limit refusal. */
    public static boolean isMerchantLimit(int status, String providerMessage) {
        return status == 423
                || (providerMessage != null
                        && MERCHANT_LIMIT_PATTERN.matcher(providerMessage).find());
    }

    /** True when the provider message is a credential/reachability failure of ours. */
    public static boolean isUnavailableMessage(String providerMessage) {
        return providerMessage != null
                && UNAVAILABLE_PATTERN.matcher(providerMessage).find();
    }

    /**
     * Provider wording with the provider name swapped for
     * "Mobile money" — no provider branding user-side. Null/blank in,
     * null out.
     */
    public static String scrubMessage(String providerMessage) {
        if (providerMessage == null || providerMessage.isBlank()) return null;
        return PROVIDER_NAME_PATTERN.matcher(providerMessage.trim())
                .replaceAll("Mobile money");
    }

    private static Object firstNonNull(Object... values) {
        for (Object value : values) {
            if (value != null) return value;
        }
        return null;
    }
}
