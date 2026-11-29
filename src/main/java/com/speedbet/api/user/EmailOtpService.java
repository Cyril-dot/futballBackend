package com.speedbet.api.user;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.superadmin.SmtpSettingsService;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * MSport email OTP — the verification checker that replaced Reoon.
 * A 6-digit code is mailed through the super-admin-configured Gmail
 * SMTP account; entering the code proves the mailbox (receipt +
 * access), which is stronger than Reoon POWER's existence check — and
 * it is free. NO LINK is ever sent: the code is the whole proof.
 *
 * Rules: code TTL 10 minutes, single-use, max 5 verify attempts then
 * the code is invalidated, resend cooldown 60s, send rate limit 5/hour
 * per email + 20/hour per IP. Codes are never returned in any response
 * and the plain code is never stored or logged — only its SHA-256 hash.
 * A successful signup-purpose verification issues a short-lived
 * one-time token (also hashed, 10 minutes, single-use) that register
 * must present — that is what proves the mailbox at account creation.
 *
 * {@link #configured()} is THE single gate the whole email
 * verification system consults (switch on + username + app password
 * resolve): the JwtAuthFilter gates, the login/refresh gates, the
 * expiry job and the public availability endpoint all read it, so the
 * frontend and the backend can never disagree about whether
 * verification is on. When it is false, verification is off for all:
 * no codes, no deadlines, no blocks, no deletions.
 *
 * Gmail failure reasons are preserved, never collapsed to a generic
 * "could not send" (see {@link #mapSmtpFailure}): a wrong app
 * password (535), an unreachable Gmail host and a Gmail rate limit
 * are three different outcomes with three different messages, and the
 * SMTP response is logged at each decision point.
 */
@Service
@RequiredArgsConstructor
public class EmailOtpService {

    private static final Logger log = LoggerFactory.getLogger(EmailOtpService.class);

    private static final int CODE_TTL_MINUTES = 10;
    private static final int TOKEN_TTL_MINUTES = 10;
    private static final int MAX_ATTEMPTS = 5;
    private static final int RESEND_COOLDOWN_SECONDS = 60;
    private static final int SENDS_PER_EMAIL_PER_HOUR = 5;
    private static final int SENDS_PER_IP_PER_HOUR = 20;

    private static final Pattern EMAIL_FORMAT = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern CODE_FORMAT = Pattern.compile("^\\d{6}$");

    private final OtpCodeRepository otpRepo;
    private final SmtpSettingsService smtpSettings;

    /** OTP purposes — the wire values are "signup", "verify" and "update-email". */
    public enum Purpose {
        SIGNUP, VERIFY, UPDATE_EMAIL;

        public static Purpose parse(String raw) {
            if (raw == null) return null;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "signup" -> SIGNUP;
                case "verify" -> VERIFY;
                case "update-email" -> UPDATE_EMAIL;
                default -> null;
            };
        }

        public String wire() {
            return switch (this) {
                case SIGNUP -> "signup";
                case VERIFY -> "verify";
                case UPDATE_EMAIL -> "update-email";
            };
        }
    }

    public record SendOutcome(boolean sent, String email, int resendAfterSeconds) {
    }

    /** {@code otpToken} is present only for a successful signup-purpose verify — register must present it. */
    public record VerifyOutcome(boolean verified, String otpToken) {
    }

    /** One mapped Gmail failure: a distinct code and a message that keeps the provider's reason. */
    public record SmtpFailure(String code, String message) {
    }

    /**
     * True when a username + app password resolve (stored or env).
     * There is no switch any more: credentials present means ON.
     * NEVER throws — a failure reading the settings reads as
     * "not configured" (dormant); it must never 500 a login or a
     * request.
     */
    public boolean configured() {
        try {
            return smtpSettings.configured();
        } catch (Exception e) {
            return false;
        }
    }

    /** Client IP for the per-IP send limit: X-Forwarded-For first hop, else the remote address. */
    public static String clientIp(HttpServletRequest req) {
        if (req == null) return null;
        String forwarded = req.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return req.getRemoteAddr();
    }

    /**
     * Sends a fresh 6-digit code to {@code targetEmail} for the given
     * purpose. When SMTP is off/unconfigured this fails CLOSED (400
     * "Email verification is not configured") — the OTP path never runs
     * without a sender. Rate limits answer 429 with a retry hint; a
     * Gmail failure answers 502 with the mapped provider reason (see
     * {@link #mapSmtpFailure}). A failed Gmail send does not burn the
     * recipient's allowance: the just-created row is removed so the
     * next send is not blocked by the cooldown or the hourly count.
     */
    @Transactional
    public SendOutcome sendCode(String targetEmail, Purpose purpose, String requestIp) {
        String email = normalizeEmail(targetEmail);
        if (email == null || !EMAIL_FORMAT.matcher(email).matches()) {
            throw ApiException.badRequest("Please enter a valid email address.");
        }
        if (purpose == null) throw ApiException.badRequest("A verification purpose is required.");
        if (!configured()) {
            throw ApiException.badRequest("Email verification is not configured");
        }

        LocalDateTime oneHourAgo = LocalDateTime.now().minusHours(1);
        long sentToEmail = otpRepo.countByEmailAndPurposeAndCreatedAtAfter(email, purpose.name(), oneHourAgo);
        if (sentToEmail >= SENDS_PER_EMAIL_PER_HOUR) {
            log.warn("otp: send rate-limited email='{}' purpose='{}' sentThisHour={}", email, purpose, sentToEmail);
            throw ApiException.tooManyRequests("OTP_RATE_LIMITED",
                    "Too many codes sent to this email address. Please try again in an hour.");
        }
        if (requestIp != null && !requestIp.isBlank()) {
            long sentFromIp = otpRepo.countByRequestIpAndCreatedAtAfter(requestIp, oneHourAgo);
            if (sentFromIp >= SENDS_PER_IP_PER_HOUR) {
                log.warn("otp: send rate-limited ip='{}' purpose='{}' sentThisHour={}", requestIp, purpose, sentFromIp);
                throw ApiException.tooManyRequests("OTP_RATE_LIMITED",
                        "Too many codes sent from this connection. Please try again in an hour.");
            }
        }
        var latest = otpRepo.findTopByEmailAndPurposeOrderByCreatedAtDesc(email, purpose.name());
        if (latest.isPresent() && !latest.get().isUsed()
                && latest.get().getExpiresAt().isAfter(LocalDateTime.now())
                && latest.get().getCreatedAt().plusSeconds(RESEND_COOLDOWN_SECONDS).isAfter(LocalDateTime.now())) {
            long wait = RESEND_COOLDOWN_SECONDS
                    - java.time.Duration.between(latest.get().getCreatedAt(), LocalDateTime.now()).getSeconds();
            throw ApiException.tooManyRequests("OTP_RESEND_TOO_SOON",
                    "Please wait " + Math.max(wait, 1) + " seconds before requesting a new code.");
        }

        // A fresh code supersedes any earlier unused one for this address + purpose.
        List<OtpCode> superseded = otpRepo.findByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(email, purpose.name());
        for (OtpCode old : superseded) {
            old.setUsed(true);
            otpRepo.save(old);
        }

        String code = generateCode();
        OtpCode row = OtpCode.builder()
                .email(email)
                .purpose(purpose.name())
                .codeHash(sha256Hex(code))
                .expiresAt(LocalDateTime.now().plusMinutes(CODE_TTL_MINUTES))
                .attempts(0)
                .used(false)
                .requestIp(requestIp)
                .tokenUsed(false)
                .createdAt(LocalDateTime.now())
                .build();
        otpRepo.save(row);
        try {
            sendMail(email, code);
        } catch (ApiException e) {
            // The code never reached the inbox — do not burn the
            // recipient's allowance on a failed send.
            otpRepo.delete(row);
            throw e;
        }
        log.info("otp: code sent email='{}' purpose='{}'", email, purpose);
        return new SendOutcome(true, email, RESEND_COOLDOWN_SECONDS);
    }

    /**
     * Verifies a code. Wrong code → 400 INVALID_CODE (attempts left in
     * the message); expired → 400 CODE_EXPIRED; 5 wrong attempts →
     * 400 CODE_LOCKED and the code is invalidated. A match consumes the
     * code (single-use); for signup it also issues the one-time token
     * register must present. The failed-attempt counter is saved before
     * the error is thrown, so the transaction must commit on
     * ApiException — otherwise a wrong guess would never count and the
     * lockout could never trigger.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public VerifyOutcome verifyCode(String email, String code, Purpose purpose) {
        String normalized = normalizeEmail(email);
        if (normalized == null || !EMAIL_FORMAT.matcher(normalized).matches()) {
            throw ApiException.badRequest("Please enter a valid email address.");
        }
        if (purpose == null) throw ApiException.badRequest("A verification purpose is required.");
        if (code == null || !CODE_FORMAT.matcher(code.trim()).matches()) {
            throw ApiException.badRequest("INVALID_CODE", "Enter the 6-digit code we sent to your email.");
        }
        var rowOpt = otpRepo.findTopByEmailAndPurposeOrderByCreatedAtDesc(normalized, purpose.name());
        if (rowOpt.isEmpty()) {
            throw ApiException.badRequest("INVALID_CODE",
                    "No verification code was sent to this email address. Please request a new code.");
        }
        OtpCode row = rowOpt.get();
        if (row.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw ApiException.badRequest("CODE_EXPIRED",
                    "This code has expired. Please request a new code.");
        }
        if (row.isUsed()) {
            if (row.getAttempts() >= MAX_ATTEMPTS) {
                throw ApiException.badRequest("CODE_LOCKED",
                        "Too many wrong attempts. Please request a new code.");
            }
            throw ApiException.badRequest("INVALID_CODE",
                    "This code has already been used. Please request a new code.");
        }
        if (row.getAttempts() >= MAX_ATTEMPTS) {
            throw ApiException.badRequest("CODE_LOCKED",
                    "Too many wrong attempts. Please request a new code.");
        }
        if (!MessageDigest.isEqual(
                row.getCodeHash().getBytes(StandardCharsets.UTF_8),
                sha256Hex(code.trim()).getBytes(StandardCharsets.UTF_8))) {
            row.setAttempts(row.getAttempts() + 1);
            if (row.getAttempts() >= MAX_ATTEMPTS) {
                row.setUsed(true);
                otpRepo.save(row);
                log.warn("otp: code locked email='{}' purpose='{}' attempts={}", normalized, purpose, row.getAttempts());
                throw ApiException.badRequest("CODE_LOCKED",
                        "Too many wrong attempts. Please request a new code.");
            }
            otpRepo.save(row);
            int left = MAX_ATTEMPTS - row.getAttempts();
            throw ApiException.badRequest("INVALID_CODE",
                    "Wrong code. " + left + (left == 1 ? " attempt" : " attempts") + " left.");
        }
        row.setUsed(true);
        String otpToken = null;
        if (purpose == Purpose.SIGNUP) {
            otpToken = UUID.randomUUID().toString();
            row.setTokenHash(sha256Hex(otpToken));
            row.setTokenExpiresAt(LocalDateTime.now().plusMinutes(TOKEN_TTL_MINUTES));
            row.setTokenUsed(false);
        }
        otpRepo.save(row);
        log.info("otp: code verified email='{}' purpose='{}'", normalized, purpose);
        return new VerifyOutcome(true, otpToken);
    }

    /**
     * Consumes a signup token issued by {@link #verifyCode} for this
     * email. Single-use, 10 minutes from issue. Returns true only when
     * the token is valid and is now consumed — register calls this and
     * refuses the signup when it returns false.
     */
    @Transactional
    public boolean consumeSignupToken(String email, String token) {
        String normalized = normalizeEmail(email);
        if (normalized == null || token == null || token.isBlank()) return false;
        var rowOpt = otpRepo.findTopByEmailAndPurposeAndTokenHashOrderByCreatedAtDesc(
                normalized, Purpose.SIGNUP.name(), sha256Hex(token.trim()));
        if (rowOpt.isEmpty()) return false;
        OtpCode row = rowOpt.get();
        if (row.isTokenUsed()) return false;
        if (row.getTokenExpiresAt() == null || row.getTokenExpiresAt().isBefore(LocalDateTime.now())) return false;
        row.setTokenUsed(true);
        otpRepo.save(row);
        log.info("otp: signup token consumed email='{}'", normalized);
        return true;
    }

    /**
     * Sends the code through the configured Gmail SMTP account
     * (smtp.gmail.com:587, STARTTLS, stored username + decrypted app
     * password). The sender is built fresh from the resolved settings
     * on every send. On any Gmail failure the mapped provider reason
     * is thrown (502, distinct code — never a generic "could not send").
     */
    private void sendMail(String to, String code) {
        var resolved = smtpSettings.resolved();
        if (resolved.username() == null || resolved.username().isBlank()
                || resolved.password() == null || resolved.password().isBlank()) {
            throw ApiException.badRequest("Email verification is not configured");
        }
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
            helper.setSubject("Your MegaSport verification code");
            helper.setText("Your MegaSport verification code is: " + code
                    + "\n\nThis code expires in 10 minutes. Never share this code with anyone — "
                    + "MegaSport staff will never ask for it.", false);
            sender.send(message);
        } catch (Exception e) {
            SmtpFailure failure = mapSmtpFailure(e);
            log.warn("otp: gmail send failed email='{}' smtpCode='{}' smtpReason='{}' cause='{}'",
                    to, failure.code(), failure.message(), rootMessage(e));
            throw new ApiException(failure.message(), HttpStatus.BAD_GATEWAY, failure.code());
        }
    }

    /**
     * Maps a Gmail send failure to its own outcome. Each failure class
     * is distinct — a wrong app password (535), an unreachable Gmail
     * host and a Gmail rate limit never collapse into one generic
     * reason. The provider's own message is kept on the catch-all
     * outcome; a missing reason is a defect in this mapping, not
     * something to paper over. Pure function — see
     * EmailOtpSmtpFailureMappingTest.
     */
    public static SmtpFailure mapSmtpFailure(Exception e) {
        if (e instanceof MailAuthenticationException) {
            return new SmtpFailure("SMTP_AUTH_FAILED",
                    "The mail service could not sign in to Gmail — the app password needs checking.");
        }
        if (hasConnectFailure(e)) {
            return new SmtpFailure("SMTP_UNREACHABLE",
                    "Could not reach Gmail — check the connection and try again.");
        }
        String chain = causeChainText(e);
        if (chain.contains("535")) {
            return new SmtpFailure("SMTP_AUTH_FAILED",
                    "The mail service could not sign in to Gmail — the app password needs checking.");
        }
        if (chain.contains("550") || chain.contains("551") || chain.contains("552") || chain.contains("553")) {
            return new SmtpFailure("SMTP_REJECTED",
                    "Gmail refused this email address — check the address and try again.");
        }
        if (chain.contains("421") || chain.contains("450") || chain.contains("451") || chain.contains("452")) {
            return new SmtpFailure("SMTP_RATE_LIMITED",
                    "Gmail is limiting mail right now — try again in a few minutes.");
        }
        if (chain.contains("UnknownHost") || chain.contains("Connection refused")
                || chain.contains("connect timed out") || chain.contains("timed out")
                || chain.contains("SocketTimeout") || chain.contains("ConnectException")) {
            return new SmtpFailure("SMTP_UNREACHABLE",
                    "Could not reach Gmail — check the connection and try again.");
        }
        String detail = rootMessage(e);
        if (detail == null || detail.isBlank()) detail = e.getClass().getSimpleName();
        if (detail.length() > 200) detail = detail.substring(0, 200);
        return new SmtpFailure("SMTP_FAILED", "Gmail could not send the code (" + detail + ").");
    }

    /**
     * True when the send failed because Gmail could not be reached.
     * JavaMailSenderImpl wraps the transport exception in a
     * MailSendException, so the outer type alone never proves the cause:
     * the whole cause chain is walked, plus every failed message the
     * MailSendException carries. The real connect failure is the mail
     * implementation's MailConnectException (Jakarta Mail / Angus —
     * matched by name below, its package differs by version) with a
     * java.net cause underneath it.
     */
    private static boolean hasConnectFailure(Exception e) {
        if (hasConnectFailureInChain(e)) return true;
        if (e instanceof MailSendException send) {
            for (Exception failed : send.getFailedMessages().values()) {
                if (hasConnectFailureInChain(failed)) return true;
            }
        }
        return false;
    }

    private static boolean hasConnectFailureInChain(Throwable t) {
        while (t != null) {
            // No import of the mail implementation's connect-failure type:
            // its package moved between JavaMail (com.sun.mail.util) and
            // Jakarta Mail / Angus (org.eclipse.angus.mail.util), so it is
            // matched by simple name, plus the JDK causes underneath it
            // and the transport's own wording.
            if ("MailConnectException".equals(t.getClass().getSimpleName())
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.SocketTimeoutException
                    || t instanceof java.net.UnknownHostException
                    || isConnectFailureMessage(t.getMessage())) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static boolean isConnectFailureMessage(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(Locale.ROOT);
        return m.contains("couldn't connect to host")
                || m.contains("connection refused")
                || m.contains("connection timed out")
                || m.contains("unknown host");
    }

    /** The exception + cause chain as one lowercased text block, for the code scan in {@link #mapSmtpFailure}. */
    private static String causeChainText(Exception e) {
        StringBuilder out = new StringBuilder();
        appendChainText(e, out);
        if (e instanceof MailSendException send) {
            for (Exception failed : send.getFailedMessages().values()) {
                appendChainText(failed, out);
            }
        }
        return out.toString();
    }

    private static void appendChainText(Throwable t, StringBuilder out) {
        while (t != null) {
            if (t.getMessage() != null) out.append(t.getMessage()).append(" ");
            out.append(t.getClass().getName()).append(" ");
            t = t.getCause();
            if (out.length() > 4000) break;
        }
    }

    /** Deepest non-blank message in the cause chain, for logging and the catch-all outcome. */
    private static String rootMessage(Exception e) {
        String last = null;
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) last = t.getMessage();
            t = t.getCause();
        }
        return last;
    }

    private static String generateCode() {
        return String.valueOf(100000 + new SecureRandom().nextInt(900000));
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is not available.", e);
        }
    }

    private static String normalizeEmail(String email) {
        if (email == null) return null;
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        return normalized.isBlank() ? null : normalized;
    }
}
