package com.speedbet.api.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.superadmin.SmtpSettingsService;
import com.speedbet.api.user.EmailOtpService;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * The ONLY mail sender left: every email goes out through the
 * super-admin-configured Gmail SMTP account (Spring Mail), the same
 * path the OTP flow uses. The old HTTP-API email service and the old
 * SMTP-relay bean are deleted, and the dead verification-link
 * endpoints went with them.
 *
 * Sender identity comes from SmtpSettings (stored-else-env), so a key
 * saved in the panel takes effect without a restart. The OTP
 * verification on/off switch is NOT consulted here: these are
 * transactional mails (password reset, withdrawal notices), not
 * verification — only a username + app password resolving matters.
 * A Gmail failure keeps the provider's reason (see
 * {@link EmailOtpService#mapSmtpFailure}) — never a generic
 * "could not send".
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SmtpMailService {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RestTemplate restTemplate = new RestTemplate();

    private final SmtpSettingsService smtpSettings;

    @Value("${app.email.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    public record IpInfo(String countryName, String countryCode, String currency, String ipAddress) {
        static IpInfo unknown() {
            return new IpInfo("Unknown", "XX", "USD", "—");
        }
    }

    private static final Map<String, String> COUNTRY_TO_CURRENCY = Map.ofEntries(
            Map.entry("US", "USD"), Map.entry("GB", "GBP"), Map.entry("EU", "EUR"),
            Map.entry("DE", "EUR"), Map.entry("FR", "EUR"), Map.entry("IT", "EUR"),
            Map.entry("ES", "EUR"), Map.entry("NL", "EUR"), Map.entry("BE", "EUR"),
            Map.entry("GH", "GHS"), Map.entry("NG", "NGN"), Map.entry("KE", "KES"),
            Map.entry("ZA", "ZAR"), Map.entry("TZ", "TZS"), Map.entry("UG", "UGX"),
            Map.entry("ET", "ETB"), Map.entry("RW", "RWF"), Map.entry("SN", "XOF"),
            Map.entry("CI", "XOF"), Map.entry("CM", "XAF"), Map.entry("ML", "XOF"),
            Map.entry("IN", "INR"), Map.entry("CN", "CNY"), Map.entry("JP", "JPY"),
            Map.entry("AU", "AUD"), Map.entry("CA", "CAD"), Map.entry("BR", "BRL"),
            Map.entry("MX", "MXN"), Map.entry("AE", "AED"), Map.entry("SA", "SAR"),
            Map.entry("EG", "EGP"), Map.entry("PK", "PKR"), Map.entry("BD", "BDT"),
            Map.entry("PH", "PHP"), Map.entry("ID", "IDR"), Map.entry("MY", "MYR"),
            Map.entry("SG", "SGD"), Map.entry("TH", "THB"), Map.entry("VN", "VND"),
            Map.entry("TR", "TRY"), Map.entry("PL", "PLN"), Map.entry("SE", "SEK"),
            Map.entry("NO", "NOK"), Map.entry("DK", "DKK"), Map.entry("CH", "CHF"),
            Map.entry("NZ", "NZD"), Map.entry("ZW", "ZWL"), Map.entry("ZM", "ZMW"),
            Map.entry("MZ", "MZN"), Map.entry("AO", "AOA"), Map.entry("BW", "BWP")
    );

    /**
     * Resolves the real public IP from a raw value that may contain a proxy chain
     * (e.g. X-Forwarded-For: "203.0.113.5, 10.0.0.1").
     * Always call this before detectIpInfo() when the IP comes from an HTTP header.
     */
    public String resolvePublicIp(String rawIp) {
        if (rawIp == null || rawIp.isBlank()) return null;
        String first = rawIp.split(",")[0].trim();
        return first.isBlank() ? null : first;
    }

    public IpInfo detectIpInfo(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) return IpInfo.unknown();

        if (ipAddress.startsWith("192.168.") || ipAddress.startsWith("10.")
                || ipAddress.startsWith("172.16.") || ipAddress.equals("127.0.0.1")
                || ipAddress.equals("0:0:0:0:0:0:0:1") || ipAddress.equals("::1")) {
            log.debug("Private/loopback IP '{}' – skipping geo-lookup", ipAddress);
            return IpInfo.unknown();
        }

        try {
            String url = String.format("http://ip-api.com/json/%s?fields=status,country,countryCode", ipAddress);
            String raw = restTemplate.getForObject(url, String.class);
            JsonNode node = objectMapper.readTree(raw);

            if (!"success".equalsIgnoreCase(node.path("status").asText())) {
                log.warn("ip-api.com non-success for IP '{}'", ipAddress);
                return IpInfo.unknown();
            }

            String countryName = node.path("country").asText("Unknown");
            String countryCode = node.path("countryCode").asText("XX").toUpperCase();
            String currency    = COUNTRY_TO_CURRENCY.getOrDefault(countryCode, "USD");

            log.info("IP {} -> country={} ({}), currency={}", ipAddress, countryName, countryCode, currency);
            return new IpInfo(countryName, countryCode, currency, ipAddress);

        } catch (Exception e) {
            log.warn("IP geo-lookup failed for '{}': {}", ipAddress, e.getMessage());
            return IpInfo.unknown();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Auth emails
    // ─────────────────────────────────────────────────────────────────────────

    public void sendPasswordResetEmail(String toEmail, String firstName, UUID userId, String token) {
        sendPasswordResetEmail(toEmail, firstName, userId, token, null);
    }

    public void sendPasswordResetEmail(String toEmail, String firstName, UUID userId, String token, String ipAddress) {
        String resetUrl = String.format("%s/auth/reset-password?token=%s&userId=%s", frontendUrl, token, userId);
        IpInfo ipInfo = detectIpInfo(resolvePublicIp(ipAddress));
        var resolved = resolvedOrThrow();
        sendEmail(resolved, toEmail, "Reset your password",
                buildPasswordResetEmailHtml(resolved.fromAddress(), firstName, resetUrl, ipInfo));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Withdrawal emails
    // Caller should pass: toEmail, firstName, lastName, phone, userCountry (from User entity),
    // amount, currency, processedAt, and optionally the raw IP string from X-Forwarded-For.
    // ─────────────────────────────────────────────────────────────────────────

    public void sendWithdrawalConfirmedEmail(
            String toEmail, String firstName, String lastName,
            String phone, String userCountry,
            BigDecimal amount, String currency, LocalDateTime processedAt) {
        sendWithdrawalConfirmedEmail(toEmail, firstName, lastName, phone, userCountry, amount, currency, processedAt, null);
    }

    public void sendWithdrawalConfirmedEmail(
            String toEmail, String firstName, String lastName,
            String phone, String userCountry,
            BigDecimal amount, String currency, LocalDateTime processedAt, String ipAddress) {
        IpInfo ipInfo = detectIpInfo(resolvePublicIp(ipAddress));
        var resolved = resolvedOrThrow();
        sendEmail(resolved, toEmail, "Withdrawal approved",
                buildWithdrawalConfirmedHtml(resolved.fromAddress(), firstName, lastName, toEmail, phone, userCountry, amount, currency, processedAt, ipInfo));
    }

    public void sendWithdrawalRejectedEmail(
            String toEmail, String firstName, String lastName,
            String phone, String userCountry,
            BigDecimal amount, String currency, String reason, LocalDateTime processedAt) {
        sendWithdrawalRejectedEmail(toEmail, firstName, lastName, phone, userCountry, amount, currency, reason, processedAt, null);
    }

    public void sendWithdrawalRejectedEmail(
            String toEmail, String firstName, String lastName,
            String phone, String userCountry,
            BigDecimal amount, String currency, String reason, LocalDateTime processedAt, String ipAddress) {
        IpInfo ipInfo = detectIpInfo(resolvePublicIp(ipAddress));
        var resolved = resolvedOrThrow();
        sendEmail(resolved, toEmail, "Withdrawal request declined",
                buildWithdrawalRejectedHtml(resolved.fromAddress(), firstName, lastName, toEmail, phone, userCountry, amount, currency, reason, processedAt, ipInfo));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Core send helper — Gmail SMTP via the super-admin-configured account
    // ─────────────────────────────────────────────────────────────────────────

    /** Resolves the Gmail account or fails with a plain message naming the fix. */
    private SmtpSettingsService.Resolved resolvedOrThrow() {
        SmtpSettingsService.Resolved resolved;
        try {
            resolved = smtpSettings.resolved();
        } catch (Exception e) {
            log.warn("mail: SMTP settings could not be resolved: {}", e.getMessage());
            throw ApiException.badRequest("SMTP_NOT_CONFIGURED",
                    "Email service is not configured — set the Gmail account in the super-admin panel.");
        }
        if (resolved.username() == null || resolved.username().isBlank()
                || resolved.password() == null || resolved.password().isBlank()) {
            throw ApiException.badRequest("SMTP_NOT_CONFIGURED",
                    "Email service is not configured — set the Gmail account in the super-admin panel.");
        }
        return resolved;
    }

    private void sendEmail(SmtpSettingsService.Resolved resolved, String to, String subject, String htmlContent) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(resolved.host());
        sender.setPort(resolved.port());
        sender.setUsername(resolved.username());
        sender.setPassword(resolved.password());
        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "15000");
        props.put("mail.smtp.writetimeout", "10000");
        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(resolved.fromAddress());
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(htmlContent, true);
            sender.send(message);
            log.info("Email sent to {}: {}", to, subject);
        } catch (Exception e) {
            EmailOtpService.SmtpFailure failure = EmailOtpService.mapSmtpFailure(e);
            log.warn("mail: gmail send failed to='{}' subject='{}' smtpCode='{}' smtpReason='{}'",
                    to, subject, failure.code(), failure.message());
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Shared layout helpers
    // ─────────────────────────────────────────────────────────────────────────

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a");

    private String wrap(String fromAddress, String accentColor, String preheader, String bodyHtml) {
        return String.format("""
            <!DOCTYPE html>
            <html lang="en">
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <meta name="color-scheme" content="light">
                <style>
                    @import url('https://fonts.googleapis.com/css2?family=DM+Sans:wght@400;500;600&display=swap');
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                        background-color: #f4f4f0;
                        font-family: 'DM Sans', Helvetica, Arial, sans-serif;
                        font-size: 15px;
                        color: #1a1a1a;
                        -webkit-font-smoothing: antialiased;
                    }
                    .email-wrapper { max-width: 560px; margin: 40px auto; padding: 0 16px 40px; }
                    .sender-bar { display: flex; align-items: center; gap: 10px; padding: 0 0 20px; }
                    .sender-dot { width: 10px; height: 10px; border-radius: 50%%; background: %s; flex-shrink: 0; }
                    .sender-address { font-size: 12px; color: #888; letter-spacing: 0.02em; }
                    .card { background: #ffffff; border-radius: 12px; overflow: hidden; border: 1px solid #e8e8e4; }
                    .card-stripe { height: 4px; background: %s; }
                    .card-body { padding: 36px 40px 32px; }
                    .greeting { font-size: 22px; font-weight: 600; color: #1a1a1a; margin-bottom: 12px; line-height: 1.3; }
                    .body-text { font-size: 15px; color: #555; line-height: 1.7; margin-bottom: 24px; }
                    .btn { display: inline-block; background: %s; color: #ffffff !important; text-decoration: none; font-size: 14px; font-weight: 600; padding: 12px 28px; border-radius: 8px; letter-spacing: 0.01em; }
                    .btn-row { margin: 28px 0 20px; }
                    .fallback-link { font-size: 12px; color: #aaa; word-break: break-all; margin-top: 12px; }
                    .fallback-link a { color: #aaa; }
                    .info-box { border-radius: 8px; padding: 14px 16px; margin: 20px 0; font-size: 13px; line-height: 1.6; }
                    .info-box.neutral { background: #f7f7f4; color: #555; border: 1px solid #e8e8e4; }
                    .info-box.warning { background: #fffbeb; color: #7c5a00; border: 1px solid #f0d060; }
                    .info-box.success { background: #f0faf4; color: #1a6640; border: 1px solid #b2dfc2; }
                    .info-box.danger  { background: #fff4f4; color: #8b1a1a; border: 1px solid #f0b2b2; }
                    .detail-table { width: 100%%; border-collapse: collapse; margin: 20px 0; font-size: 13px; }
                    .detail-table tr { border-bottom: 1px solid #f0f0ec; }
                    .detail-table tr:last-child { border-bottom: none; }
                    .detail-table td { padding: 10px 0; vertical-align: top; }
                    .detail-table .lbl { color: #999; width: 46%%; font-weight: 500; }
                    .detail-table .val { color: #1a1a1a; font-weight: 600; text-align: right; }
                    .val.green { color: #1a6640; }
                    .val.red   { color: #8b1a1a; }
                    .divider   { border: none; border-top: 1px solid #f0f0ec; margin: 24px 0; }
                    .ip-snippet { font-size: 11px; color: #bbb; margin-top: 20px; line-height: 1.8; }
                    .footer { text-align: center; padding-top: 24px; font-size: 11px; color: #bbb; line-height: 1.8; }
                </style>
            </head>
            <body>
                <span style="display:none;max-height:0;overflow:hidden;mso-hide:all;">%s</span>
                <div class="email-wrapper">
                    <div class="sender-bar">
                        <div class="sender-dot"></div>
                        <span class="sender-address">%s</span>
                    </div>
                    <div class="card">
                        <div class="card-stripe"></div>
                        <div class="card-body">%s</div>
                    </div>
                    <div class="footer">&copy; 2026 %s &nbsp;&middot;&nbsp; All rights reserved</div>
                </div>
            </body>
            </html>
            """,
                accentColor, accentColor, accentColor,
                preheader, fromAddress, bodyHtml, fromAddress
        );
    }

    private String ipSnippet(IpInfo ip) {
        if ("XX".equals(ip.countryCode())) return "";
        return String.format("""
            <div class="ip-snippet">
                Location detected &nbsp;&middot;&nbsp; %s &nbsp;&middot;&nbsp; IP: %s
            </div>
            """, ip.countryName(), ip.ipAddress());
    }

    /** Returns a non-blank string or a fallback dash. */
    private String orDash(String val) {
        return (val != null && !val.isBlank()) ? val : "—";
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HTML builders
    // ─────────────────────────────────────────────────────────────────────────

    private String buildPasswordResetEmailHtml(String fromAddress, String firstName, String resetUrl, IpInfo ip) {
        String body = String.format("""
            <p class="greeting">Password reset request</p>
            <p class="body-text">
                Hi %s, we received a request to reset the password for your account.
                Click the button below — this link expires in <strong>1 hour</strong>.
            </p>
            <div class="info-box warning"><strong>Not you?</strong>&nbsp; If you didn't request this, ignore this email. Your password will remain unchanged.</div>
            <div class="btn-row"><a href="%s" class="btn">Reset password</a></div>
            <p class="fallback-link">Or paste this link in your browser:<br><a href="%s">%s</a></p>
            %s
            """, firstName, resetUrl, resetUrl, resetUrl, ipSnippet(ip));
        return wrap(fromAddress, "#1a1a1a", "You requested a password reset.", body);
    }

    private String buildWithdrawalConfirmedHtml(
            String fromAddress,
            String firstName, String lastName, String email, String phone, String userCountry,
            BigDecimal amount, String currency,
            LocalDateTime processedAt, IpInfo ip) {

        String fullName      = orDash(firstName) + (lastName != null && !lastName.isBlank() ? " " + lastName : "");
        String displayCurrency = (currency != null && !currency.isBlank()) ? currency : ip.currency();
        String fmtAmount     = String.format("%s %,.2f", displayCurrency, amount);
        String fmtDate       = processedAt != null ? processedAt.format(DT_FMT) : "—";
        // Prefer country from User entity; fall back to IP-detected country
        String displayCountry = (userCountry != null && !userCountry.isBlank()) ? userCountry : ip.countryName();
        String dashboard     = frontendUrl + "/admin/withdrawals";

        // Only show country row if we actually have one
        String countryRow = !"—".equals(displayCountry) && !"Unknown".equals(displayCountry)
                ? String.format("<tr><td class=\"lbl\">Country</td><td class=\"val\">%s</td></tr>", displayCountry)
                : "";

        String body = String.format("""
            <p class="greeting">Withdrawal approved</p>
            <p class="body-text">Hi %s, your withdrawal has been processed successfully.
            Your funds will be added to your wallet within the next <strong>5 minutes</strong>. Thank you!</p>
            <table class="detail-table">
                <tr><td class="lbl">Name</td><td class="val">%s</td></tr>
                <tr><td class="lbl">Email</td><td class="val">%s</td></tr>
                <tr><td class="lbl">Phone</td><td class="val">%s</td></tr>
                %s
                <tr><td class="lbl">Amount</td><td class="val green">%s</td></tr>
                <tr><td class="lbl">Status</td><td class="val green">Approved</td></tr>
                <tr><td class="lbl">Processed</td><td class="val">%s</td></tr>
            </table>
            <div class="info-box success">Your funds will be available in your wallet within <strong>5 minutes</strong>.</div>
            <div class="btn-row"><a href="%s" class="btn">View in dashboard</a></div>
            <p style="font-size:12px;color:#bbb;">Questions? Reply to this email.</p>
            %s
            """,
                firstName,
                fullName,
                orDash(email),
                orDash(phone),
                countryRow,
                fmtAmount,
                fmtDate,
                dashboard,
                ipSnippet(ip));

        return wrap(fromAddress, "#1a6640", "Your withdrawal has been approved.", body);
    }

    private String buildWithdrawalRejectedHtml(
            String fromAddress,
            String firstName, String lastName, String email, String phone, String userCountry,
            BigDecimal amount, String currency, String reason,
            LocalDateTime processedAt, IpInfo ip) {

        String fullName       = orDash(firstName) + (lastName != null && !lastName.isBlank() ? " " + lastName : "");
        String displayCurrency = (currency != null && !currency.isBlank()) ? currency : ip.currency();
        String fmtAmount      = String.format("%s %,.2f", displayCurrency, amount);
        String fmtDate        = processedAt != null ? processedAt.format(DT_FMT) : "—";
        String displayCountry = (userCountry != null && !userCountry.isBlank()) ? userCountry : ip.countryName();
        String reasonText     = (reason != null && !reason.isBlank()) ? reason : "No specific reason provided.";
        String dashboard     = frontendUrl + "/admin/withdrawals";

        String countryRow = !"—".equals(displayCountry) && !"Unknown".equals(displayCountry)
                ? String.format("<tr><td class=\"lbl\">Country</td><td class=\"val\">%s</td></tr>", displayCountry)
                : "";

        String body = String.format("""
            <p class="greeting">Withdrawal declined</p>
            <p class="body-text">Hi %s, unfortunately your withdrawal request could not be processed. The withdrawn amount stays deducted from the wallet balance.</p>
            <table class="detail-table">
                <tr><td class="lbl">Name</td><td class="val">%s</td></tr>
                <tr><td class="lbl">Email</td><td class="val">%s</td></tr>
                <tr><td class="lbl">Phone</td><td class="val">%s</td></tr>
                %s
                <tr><td class="lbl">Amount</td><td class="val red">%s</td></tr>
                <tr><td class="lbl">Status</td><td class="val red">Declined</td></tr>
                <tr><td class="lbl">Processed</td><td class="val">%s</td></tr>
            </table>
            <div class="info-box danger"><strong>Reason:</strong>&nbsp; %s</div>
            <div class="info-box neutral">The withdrawn amount is <strong>not refunded</strong>. You may submit a new withdrawal request after resolving the issue above.</div>
            <div class="btn-row"><a href="%s" class="btn">View in dashboard</a></div>
            <p style="font-size:12px;color:#bbb;">If you believe this is a mistake, reply to this email.</p>
            %s
            """,
                firstName,
                fullName,
                orDash(email),
                orDash(phone),
                countryRow,
                fmtAmount,
                fmtDate,
                reasonText,
                dashboard,
                ipSnippet(ip));

        return wrap(fromAddress, "#8b1a1a", "Your withdrawal request was declined.", body);
    }
}
