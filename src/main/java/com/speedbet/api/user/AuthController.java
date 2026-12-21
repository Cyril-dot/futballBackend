package com.speedbet.api.user;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.common.MsportOrigin;
import com.speedbet.api.config.SmtpMailService;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.security.JwtService;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
// NOTE (15 Oct 2026): 7UP BET extras reverted per owner request —
// OTP/ShinobiPay/welcome-bonus/phone-login removed. Only the
// Champions League ESPN slug fix remains from the Oct integration work.
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final UserService userService;
    private final JwtService jwtService;
    private final AuthenticationManager authManager;
    private final ReferralService referralService;
    private final SmtpMailService smtpMailService;
    private final ReoonEmailService reoonEmailService;
    private final EmailOtpService emailOtpService;

    /** Minimal shape check for the email-update flow (Reoon does the real verdict when configured). */
    private static final Pattern EMAIL_FORMAT = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    /** Validate-email response: {@code reason} is present only when the address is invalid. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ValidateEmailResponse(boolean valid, String status, String reason) {
    }

    /** Verify-now response: {@code inconclusive} + {@code reason} are present only when the check could not decide. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VerifyEmailNowResponse(boolean verified, Boolean inconclusive, String reason) {
    }

    /** Send-OTP response: {@code resendAfterSeconds} is the cooldown before a new code can be requested. */
    public record SendOtpResponse(boolean sent, String email, int resendAfterSeconds) {
    }

    /** Verify-OTP response: {@code otpToken} is present only for a successful signup-purpose verify — register must present it. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VerifyOtpResponse(boolean verified, String otpToken) {
    }

    @Value("${app.jwt.refresh-token-expiry-days:30}")
    private int refreshExpiryDays;

    @Value("${app.platform.demo-mode:false}")
    private boolean demoMode;

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthDtos.AuthResponse>> register(
            HttpServletRequest httpReq,
            @Valid @RequestBody AuthDtos.RegisterRequest req,
            HttpServletResponse res) {
        log.info("register: request received for email='{}'", req.email());

        // CrownBet only: a referral code is compulsory and must resolve
        // to a valid link. Scoped by exact Origin because CrownBet sends
        // X-Client: msport like the original MSport skin, so X-Client
        // cannot separate them — Origin can, and no other skin sends
        // this one. Checked BEFORE the OTP token below is consumed, so
        // a refused signup does not burn the one-time token. Every
        // other origin keeps today's behaviour (ref optional, a bad
        // code never blocks). If CrownBet moves domain, add the new
        // origin here and to SecurityConfig's CORS allowlist together.
        boolean crownBetOrigin = MsportOrigin.isCrownBet(httpReq);

        // CrownBet accounts are phone-only: email is NOT compulsory and
        // no email OTP is involved (see the OTP block below). Every
        // other origin keeps today's rule — a valid email is required,
        // refused here with the same message the DTO's @NotBlank/@Email
        // used to produce. An email supplied from CrownBet is still
        // accepted and stored (unverified, like any non-OTP signup).
        String email = (req.email() == null || req.email().isBlank())
                ? null : req.email().trim().toLowerCase();
        if (!crownBetOrigin && (email == null || !EMAIL_FORMAT.matcher(email).matches())) {
            throw ApiException.badRequest("Valid email required");
        }
        if (crownBetOrigin && (req.phone() == null || req.phone().isBlank())) {
            throw ApiException.badRequest("PHONE_REQUIRED",
                    "A phone number is required to create your CrownBet account.");
        }

        // The CrownBet frontend sends the code as referralCode, older
        // clients as ref — accept either.
        String refCode = (req.ref() != null && !req.ref().isBlank())
                ? req.ref() : req.referralCode();
        boolean refSupplied = refCode != null && !refCode.isBlank();
        var resolution = referralService.resolveRegistrationReferral(refCode, email);
        if (crownBetOrigin && !refSupplied) {
            throw ApiException.badRequest("REFERRAL_REQUIRED",
                    "A referral code is required to create your CrownBet account.");
        }
        if (crownBetOrigin && !resolution.refValid()) {
            throw ApiException.badRequest("REFERRAL_INVALID",
                    "That referral code isn't valid — check it and try again.");
        }

        // MSport only: no account is created until the mailbox is proved
        // with the emailed 6-digit code. The frontend sends the code
        // first (POST /api/auth/send-otp, purpose signup), the user
        // enters it (POST /api/auth/verify-otp), and register presents
        // the one-time token that verify issued. A missing, expired or
        // already-used token refuses the signup — a fake mail never
        // receives a code, so it can never get an account. Other skins
        // keep today's behaviour (no OTP call). When OTP verification is
        // off (SMTP not configured) the token is not required at all —
        // the system is dormant.
        boolean otpVerified = false;
        // CrownBet is exempt: phone-only accounts have no mailbox to
        // prove, so no otpToken is required or consumed there. MSport
        // proper (any other msport origin) is unchanged.
        if (!crownBetOrigin && MsportOrigin.isMsport(httpReq) && emailOtpService.configured()) {
            String token = req.otpToken();
            if (token == null || token.isBlank()
                    || !emailOtpService.consumeSignupToken(email, token)) {
                throw ApiException.badRequest("OTP_REQUIRED",
                        "Verify your email first — enter the code we sent you.");
            }
            otpVerified = true;
        }

        // Referral resolution happened above (before OTP consumption).
        // Outside CrownBet a bad code still never blocks registration:
        // it resolves to no attribution plus refValid=false.
        UUID refLinkId = resolution.linkId();

        var user = userService.register(
                email, req.password(), req.firstName(),
                req.lastName(), req.phone(), req.country(), refLinkId,
                crownBetOrigin
        );

        // MSport only: the OTP proved the mailbox before the account
        // existed, so the account is created verified — no deadline, no
        // popup, no login-time check. The checked flag is remembered for
        // the same reason the old Reoon path remembered it.
        if (otpVerified) {
            user.setEmailVerified(true);
            user.setEmailVerifiedAt(LocalDateTime.now());
            user.setEmailReoonChecked(true);
            userService.save(user);
        }

        // MSport only: the 24h verification clock starts at signup for
        // accounts that still need to verify. An OTP-verified account
        // has nothing pending, so it gets no deadline. Staff never get
        // a deadline; other skins get none. Updating the email does NOT
        // extend it. And when verification is OFF (SMTP not configured)
        // no deadline is set at all — the system is dormant.
        // CrownBet never gets a deadline: phone-only accounts have no
        // email to verify (they are created emailVerified=true), and a
        // CrownBet signup that did supply an email must not be put on
        // the MSport 24h clock either. If that account later signs in
        // on MSport proper, the login path starts its clock then, as
        // for any pre-existing unverified account.
        if (!crownBetOrigin && MsportOrigin.isMsport(httpReq) && user.getRole() == UserRole.USER
                && emailOtpService.configured() && !otpVerified) {
            user.setEmailVerificationDueAt(LocalDateTime.now().plusHours(24));
            userService.save(user);
        }

        if (refLinkId != null) referralService.attributeUser(refLinkId, user.getId());

        log.info("register: success for email='{}' phone='{}' refSupplied={} refValid={}",
                email, user.getPhone(), refSupplied, resolution.refValid());
        return ResponseEntity.ok(ApiResponse.ok(
                buildAuthResponse(user, res, refSupplied ? resolution.refValid() : null)));
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthDtos.AuthResponse>> login(
            HttpServletRequest httpReq,
            @Valid @RequestBody AuthDtos.LoginRequest req,
            HttpServletResponse res) {
        // Email or phone number: new clients send identifier, older ones
        // only send email, CrownBet may send phone — all land here, and
        // a phone typed into the email field works too (resolution is
        // by shape, not by field name).
        String identifier = req.identifier() != null && !req.identifier().isBlank()
                ? req.identifier().trim()
                : req.email() != null && !req.email().isBlank()
                        ? req.email().trim()
                        : req.phone();
        if (identifier == null || identifier.isBlank()) {
            throw ApiException.badRequest("Email or phone number is required");
        }
        log.info("login: attempt for identifier='{}'", identifier);
        authManager.authenticate(new UsernamePasswordAuthenticationToken(identifier, req.password()));
        var user = userService.getByIdentifier(identifier);

        // ✅ Add this check
        if (user.getStatus() == UserStatus.DISABLED) {
            throw ApiException.badRequest("Your account has been deactivated. Please contact support.");
        }

        // MSport only: an account whose 24h verification deadline passed
        // without verification is blocked — no tokens are issued. They
        // get back in by verifying (the code still works and clears the
        // block). Other skins log in as today. Staff are never blocked
        // (they never get a deadline). Skipped entirely while
        // verification is OFF (SMTP not configured) — a blocked
        // account is not enforced while off.
        if (user.isAccountBlocked() && MsportOrigin.isMsport(httpReq)
                && !MsportOrigin.isCrownBet(httpReq)
                && emailOtpService.configured()) {
            clearRefreshCookie(res);
            throw ApiException.forbidden("ACCOUNT_BLOCKED",
                    "Your account is blocked because your email was not verified within 24 hours. Verify your email to restore access.");
        }

        // MSport only, after the password is proven: a flagged (fake-mail)
        // account cannot log in — no tokens are issued. They get back in
        // only via the OTP update-email flow, which verifies the new
        // address with a code and clears the flag. Other skins log in as
        // today. Skipped entirely while verification is OFF (SMTP not
        // configured) — a flagged account is not enforced while off.
        if (user.isEmailInvalid() && MsportOrigin.isMsport(httpReq)
                && !MsportOrigin.isCrownBet(httpReq)
                && emailOtpService.configured()) {
            clearRefreshCookie(res);
            throw ApiException.unauthorized("EMAIL_INVALID",
                    "Your email address is invalid. Please update it to a valid email address.", user.getEmailVerificationDueAt());
        }

        // No login-time mailbox check anymore: OTP replaced Reoon as the
        // checker. A fake mail fails by never receiving a code, and the
        // 24h deadline + money blocks handle unverified accounts. No
        // provider credits are burned at login.

        // MSport only: a pre-existing unverified account that never got a
        // deadline (registered before this feature, or on another skin)
        // starts its 24h clock now — the login is when the verify popup
        // first tells them. Nobody is deleted before being warned. Staff
        // and verified accounts never get a deadline. The save is
        // non-essential: if it fails, the login still succeeds and the
        // deadline is set on the next login instead — a deadline write
        // must never 500 a login. And when verification is OFF (SMTP
        // not configured) no deadline is set at all — the system is
        // dormant, so no deadline can accumulate while off.
        // Phone-only CrownBet accounts (email == null) never get a
        // deadline, whichever skin they sign in on — there is no
        // mailbox to verify. They are also created emailVerified=true,
        // so this is belt-and-braces against the expiry job.
        if (MsportOrigin.isMsport(httpReq)
                && !MsportOrigin.isCrownBet(httpReq)
                && user.getRole() == UserRole.USER
                && user.getEmail() != null
                && !user.isEmailVerified()
                && !user.isEmailInvalid()
                && user.getEmailVerificationDueAt() == null
                && emailOtpService.configured()) {
            user.setEmailVerificationDueAt(LocalDateTime.now().plusHours(24));
            try {
                userService.save(user);
                log.info("login: verification deadline set for identifier='{}'", identifier);
            } catch (Exception e) {
                user.setEmailVerificationDueAt(null);
                log.warn("login: verification deadline could not be saved for identifier='{}': {} — continuing without it",
                        identifier, e.getMessage());
            }
        }

        stampCrownBetAccount(httpReq, user);

        log.info("login: success for identifier='{}'", identifier);
        return ResponseEntity.ok(ApiResponse.ok(buildAuthResponse(user, res)));
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthDtos.AuthResponse>> refresh(
            @RequestBody(required = false) AuthDtos.RefreshRequest body,
            HttpServletRequest req, HttpServletResponse res) {
        // Cookie first, then body/header: cross-site cookie blocking
        // (Safari ITP, Chrome third-party cookie rules) means the cookie
        // often never arrives from crownnbet.site, so the client also
        // stores the refresh token and presents it here. Rotation: every
        // successful refresh issues a fresh refresh token (buildAuthResponse).
        var refreshToken = extractRefreshCookie(req);
        if (refreshToken == null && body != null && body.refreshToken() != null
                && !body.refreshToken().isBlank()) {
            refreshToken = body.refreshToken().trim();
        }
        if (refreshToken == null) {
            var header = req.getHeader("X-Refresh-Token");
            if (header != null && !header.isBlank()) refreshToken = header.trim();
        }
        if (refreshToken == null) throw ApiException.badRequest("Refresh token missing");
        if (!jwtService.isRefreshToken(refreshToken)) {
            throw ApiException.badRequest("Invalid refresh token");
        }

        var email = jwtService.extractUsername(refreshToken);
        var user = (User) userService.loadUserByUsername(email);

        if (!jwtService.isValid(refreshToken, user)) throw ApiException.badRequest("Invalid refresh token");

        // MSport only: a blocked account cannot refresh its session
        // either — the logout is complete. Other skins refresh as today.
        // Skipped while verification is OFF — a blocked account is not
        // enforced while off.
        if (user.isAccountBlocked() && MsportOrigin.isMsport(req)
                && !MsportOrigin.isCrownBet(req)
                && emailOtpService.configured()) {
            clearRefreshCookie(res);
            throw ApiException.forbidden("ACCOUNT_BLOCKED",
                    "Your account is blocked because your email was not verified within 24 hours. Verify your email to restore access.");
        }

        // MSport only: a flagged (fake-mail) account cannot refresh its
        // session either — the logout is complete. Other skins refresh as today.
        // Skipped while verification is OFF — a flagged account is not
        // enforced while off.
        if (user.isEmailInvalid() && MsportOrigin.isMsport(req)
                && !MsportOrigin.isCrownBet(req)
                && emailOtpService.configured()) {
            clearRefreshCookie(res);
            throw ApiException.unauthorized("EMAIL_INVALID",
                    "Your email address is invalid. Please update it to a valid email address.", user.getEmailVerificationDueAt());
        }

        stampCrownBetAccount(req, user);

        log.info("refresh: token refreshed for email='{}'", email);
        return ResponseEntity.ok(ApiResponse.ok(buildAuthResponse(user, res)));
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(HttpServletResponse res) {
        clearRefreshCookie(res);
        log.info("logout: cookie cleared");
        return ResponseEntity.ok(ApiResponse.ok(null, "Logged out"));
    }

    @PostMapping("/demo-login")
    public ResponseEntity<ApiResponse<AuthDtos.AuthResponse>> demoLogin(
            @RequestBody AuthDtos.DemoLoginRequest req,
            HttpServletResponse res) {
        if (!demoMode) throw ApiException.notFound("Not found");

        var email = switch (req.role().toUpperCase()) {
            case "ADMIN" -> "admin1@speedbet.app";
            case "SUPER_ADMIN" -> "super@speedbet.app";
            default -> "user@speedbet.app";
        };
        var user = userService.getByEmail(email);
        log.info("demo-login: role='{}'", req.role());
        return ResponseEntity.ok(ApiResponse.ok(buildAuthResponse(user, res)));
    }

    // ── Email Verification ───────────────────────────────────────────────

    /**
     * POST /api/auth/send-otp {email, purpose, newEmail?} — MSport only.
     * Mails the 6-digit verification code through the configured Gmail
     * SMTP account. Purposes: "signup" (public — the code goes to the
     * address being registered; refused when the address is already
     * registered), "verify" (authenticated — the code goes to the
     * caller's stored address), "update-email" (public, flagged
     * accounts only — the code goes to the NEW address). NO LINK is
     * ever sent; the code is the whole proof. When SMTP is off /
     * unconfigured the endpoint refuses (400 "Email verification is not
     * configured") rather than pretending a code was sent. Rate limits
     * (5/hour per email, 20/hour per IP, 60s resend cooldown) answer
     * 429; a Gmail failure answers 502 with the mapped provider reason.
     */
    @PostMapping("/send-otp")
    public ResponseEntity<ApiResponse<SendOtpResponse>> sendOtp(
            HttpServletRequest httpReq,
            @RequestBody Map<String, String> req,
            @AuthenticationPrincipal User caller) {
        if (!MsportOrigin.isMsport(httpReq)) throw ApiException.notFound("Not found");
        var purpose = EmailOtpService.Purpose.parse(req.get("purpose"));
        if (purpose == null) throw ApiException.badRequest("A verification purpose is required.");
        if (!emailOtpService.configured()) throw ApiException.badRequest("Email verification is not configured");

        String target;
        if (purpose == EmailOtpService.Purpose.SIGNUP) {
            String email = req.get("email");
            if (email == null || email.isBlank()) throw ApiException.badRequest("Email is required");
            email = email.trim().toLowerCase();
            if (!EMAIL_FORMAT.matcher(email).matches()) {
                throw ApiException.badRequest("Please enter a valid email address.");
            }
            if (userService.existsByEmail(email)) throw ApiException.conflict("Email already registered");
            target = email;
        } else if (purpose == EmailOtpService.Purpose.VERIFY) {
            // /api/auth/** is permitAll, so an unauthenticated caller reaches here with a null principal.
            if (caller == null) throw ApiException.unauthorized("AUTH_REQUIRED", "Please log in again.");
            if (caller.isEmailVerified()) throw ApiException.badRequest("Email already verified");
            if (caller.isEmailInvalid()) {
                throw ApiException.unauthorized("EMAIL_INVALID",
                        "Your email address is invalid. Please update it to a valid email address.", caller.getEmailVerificationDueAt());
            }
            target = caller.getEmail().trim().toLowerCase();
        } else {
            // UPDATE_EMAIL — the recovery step for a flagged (fake-mail)
            // account after the backend logged it out. Only flagged
            // accounts may use it, so the endpoint cannot be used to
            // change a healthy account's email. The code goes to the
            // NEW address.
            String email = req.get("email");
            String newEmail = req.get("newEmail");
            if (email == null || email.isBlank() || newEmail == null || newEmail.isBlank()) {
                throw ApiException.badRequest("Email and newEmail are required");
            }
            email = email.trim().toLowerCase();
            newEmail = newEmail.trim().toLowerCase();
            if (!EMAIL_FORMAT.matcher(newEmail).matches()) {
                throw ApiException.badRequest("EMAIL_INVALID", "Please enter a valid email address.");
            }
            if (email.equals(newEmail)) {
                throw ApiException.badRequest("New email must be different from the current email.");
            }
            var user = userService.getByEmail(email);
            if (!user.isEmailInvalid()) {
                throw ApiException.badRequest("Email update is only available for accounts flagged with an invalid email.");
            }
            if (userService.existsByEmail(newEmail)) throw ApiException.conflict("Email already registered");
            target = newEmail;
        }

        var outcome = emailOtpService.sendCode(target, purpose, EmailOtpService.clientIp(httpReq));
        log.info("send-otp: code sent purpose='{}' email='{}'", purpose, outcome.email());
        return ResponseEntity.ok(ApiResponse.ok(
                new SendOtpResponse(outcome.sent(), outcome.email(), outcome.resendAfterSeconds())));
    }

    /**
     * POST /api/auth/verify-otp {email, code, purpose, newEmail?} —
     * MSport only. Checks the 6-digit code: wrong code → 400
     * INVALID_CODE (attempts left in the message), expired → 400
     * CODE_EXPIRED, 5 wrong attempts → 400 CODE_LOCKED. Purpose
     * "signup" (public) returns the one-time otpToken register must
     * present; "verify" (authenticated) marks the caller's stored
     * email verified on the spot (flag, deadline and block cleared);
     * "update-email" (public, flagged accounts only) applies the new
     * address on the spot, verified. No mail beyond the code, ever.
     */
    @PostMapping("/verify-otp")
    public ResponseEntity<ApiResponse<VerifyOtpResponse>> verifyOtp(
            HttpServletRequest httpReq,
            HttpServletResponse res,
            @RequestBody Map<String, String> req,
            @AuthenticationPrincipal User caller) {
        if (!MsportOrigin.isMsport(httpReq)) throw ApiException.notFound("Not found");
        var purpose = EmailOtpService.Purpose.parse(req.get("purpose"));
        if (purpose == null) throw ApiException.badRequest("A verification purpose is required.");
        if (!emailOtpService.configured()) throw ApiException.badRequest("Email verification is not configured");

        if (purpose == EmailOtpService.Purpose.SIGNUP) {
            String email = req.get("email");
            String code = req.get("code");
            if (email == null || email.isBlank() || code == null || code.isBlank()) {
                throw ApiException.badRequest("Email and code are required");
            }
            var outcome = emailOtpService.verifyCode(email.trim().toLowerCase(), code, purpose);
            return ResponseEntity.ok(ApiResponse.ok(new VerifyOtpResponse(true, outcome.otpToken())));
        }

        if (purpose == EmailOtpService.Purpose.VERIFY) {
            // /api/auth/** is permitAll, so an unauthenticated caller reaches here with a null principal.
            if (caller == null) throw ApiException.unauthorized("AUTH_REQUIRED", "Please log in again.");
            // Already verified: nothing to check.
            if (caller.isEmailVerified()) {
                return ResponseEntity.ok(ApiResponse.ok(new VerifyOtpResponse(true, null)));
            }
            // Already flagged: same as the login path — no tokens, logout.
            if (caller.isEmailInvalid()) {
                clearRefreshCookie(res);
                throw ApiException.unauthorized("EMAIL_INVALID",
                        "Your email address is invalid. Please update it to a valid email address.", caller.getEmailVerificationDueAt());
            }
            String code = req.get("code");
            if (code == null || code.isBlank()) throw ApiException.badRequest("Code is required");
            emailOtpService.verifyCode(caller.getEmail().trim().toLowerCase(), code, purpose);
            caller.setEmailVerified(true);
            caller.setEmailVerifiedAt(LocalDateTime.now());
            caller.setEmailReoonChecked(true);
            caller.setVerificationToken(null);
            // Verifying clears the deadline and restores a blocked
            // account (see verify-email) — the block existed only
            // because the email was unverified past its deadline.
            caller.setEmailVerificationDueAt(null);
            caller.setAccountBlocked(false);
            userService.save(caller);
            log.info("verify-otp: email verified via OTP for userId='{}'", caller.getId());
            return ResponseEntity.ok(ApiResponse.ok(new VerifyOtpResponse(true, null)));
        }

        // UPDATE_EMAIL — the recovery step for a flagged account. The
        // code was sent to the NEW address; a match applies it on the
        // spot, verified, with the flag, deadline and block cleared.
        String email = req.get("email");
        String newEmail = req.get("newEmail");
        String code = req.get("code");
        if (email == null || email.isBlank() || newEmail == null || newEmail.isBlank()
                || code == null || code.isBlank()) {
            throw ApiException.badRequest("Email, newEmail and code are required");
        }
        email = email.trim().toLowerCase();
        newEmail = newEmail.trim().toLowerCase();
        if (!EMAIL_FORMAT.matcher(newEmail).matches()) {
            throw ApiException.badRequest("EMAIL_INVALID", "Please enter a valid email address.");
        }
        if (email.equals(newEmail)) {
            throw ApiException.badRequest("New email must be different from the current email.");
        }
        var user = userService.getByEmail(email);
        if (!user.isEmailInvalid()) {
            throw ApiException.badRequest("Email update is only available for accounts flagged with an invalid email.");
        }
        emailOtpService.verifyCode(newEmail, code, purpose);
        // The new address may have been taken since the send — re-check
        // before applying, the same guard the old link flow applied
        // when the link was clicked.
        if (!newEmail.equalsIgnoreCase(user.getEmail()) && userService.existsByEmail(newEmail)) {
            throw ApiException.conflict("That email address is already registered.");
        }
        user.setEmail(newEmail);
        user.setPendingEmail(null);
        user.setEmailVerified(true);
        user.setEmailVerifiedAt(LocalDateTime.now());
        user.setEmailReoonChecked(true);
        user.setVerificationToken(null);
        user.setEmailInvalid(false);
        user.setEmailVerificationDueAt(null);
        user.setAccountBlocked(false);
        userService.save(user);
        log.info("verify-otp: email updated + verified via OTP for userId='{}'", user.getId());
        return ResponseEntity.ok(ApiResponse.ok(new VerifyOtpResponse(true, null)));
    }

    /**
     * POST /api/auth/validate-email {email} — public, MSport signup uses
     * it before register. Calls Reoon when configured; when it is not,
     * 400 "Reoon is not configured" and the frontend falls back to
     * link-only verification. NOTE: public by design, so every call burns
     * one Reoon credit — do not call it on every keystroke.
     */
    @PostMapping("/validate-email")
    public ResponseEntity<ApiResponse<ValidateEmailResponse>> validateEmail(
            @RequestBody Map<String, String> req) {
        var email = req.get("email");
        if (email == null || email.isBlank()) throw ApiException.badRequest("Email is required");
        if (!reoonEmailService.configured()) throw ApiException.badRequest("Reoon is not configured");
        var result = reoonEmailService.check(email.trim());
        return ResponseEntity.ok(ApiResponse.ok(
                new ValidateEmailResponse(result.valid(), result.status(), result.reason())));
    }

    /**
     * POST /api/auth/update-email-request {email, newEmail} — public, the
     * recovery step for a flagged (fake-mail) account after the backend
     * logged it out of MSport. Only flagged accounts may use it, so the
     * endpoint cannot be used to change a healthy account's email. NO
     * MAIL IS SENT — the new address is verified with Reoon instead: a
     * QUICK check first (invalid/disposable → 400 EMAIL_INVALID; any
     * other outcome fails open to the power step), then a POWER check,
     * which proves the individual inbox exists. Only "safe" applies the
     * new address, and it applies immediately — emailVerified is set on
     * the spot and the flag, deadline and block are cleared. One QUICK
     * credit + one POWER credit per call. When Reoon is not configured
     * the endpoint refuses (400 "Reoon is not configured") rather than
     * marking a mail verified with no check at all.
     */
    @PostMapping("/update-email-request")
    public ResponseEntity<ApiResponse<VerifyEmailNowResponse>> updateEmailRequest(
            @RequestBody Map<String, String> req) {
        var email = req.get("email");
        var newEmail = req.get("newEmail");
        if (email == null || email.isBlank() || newEmail == null || newEmail.isBlank()) {
            throw ApiException.badRequest("Email and newEmail are required");
        }
        email = email.trim().toLowerCase();
        newEmail = newEmail.trim().toLowerCase();
        if (!EMAIL_FORMAT.matcher(newEmail).matches()) {
            throw ApiException.badRequest("EMAIL_INVALID", "Please enter a valid email address.");
        }
        if (email.equals(newEmail)) {
            throw ApiException.badRequest("New email must be different from the current email.");
        }

        var user = userService.getByEmail(email);
        if (!user.isEmailInvalid()) {
            throw ApiException.badRequest("Email update is only available for accounts flagged with an invalid email.");
        }
        if (userService.existsByEmail(newEmail)) {
            throw ApiException.conflict("Email already registered");
        }
        if (!reoonEmailService.configured()) {
            throw ApiException.badRequest("Reoon is not configured");
        }

        // QUICK first: cheap reject of fake/disposable addresses. Any
        // other outcome (spamtrap, outage, timeout) fails open — the
        // power step decides, never a third-party blip.
        var quick = reoonEmailService.check(newEmail);
        if (!quick.valid()) {
            throw ApiException.badRequest("EMAIL_INVALID",
                    quick.reason() != null ? quick.reason() : "Please enter a valid email address.");
        }

        var power = reoonEmailService.checkPower(newEmail);
        if (power.outcome() == ReoonEmailService.PowerResult.Outcome.SAFE) {
            // The new address may have been taken since the conflict
            // check above — re-check before applying, the same guard
            // the old link flow applied when the link was clicked.
            if (!newEmail.equalsIgnoreCase(user.getEmail()) && userService.existsByEmail(newEmail)) {
                throw ApiException.conflict("That email address is already registered.");
            }
            user.setEmail(newEmail);
            user.setPendingEmail(null);
            user.setEmailVerified(true);
            user.setEmailVerifiedAt(LocalDateTime.now());
            user.setEmailReoonChecked(true);
            user.setVerificationToken(null);
            user.setEmailInvalid(false);
            user.setEmailVerificationDueAt(null);
            user.setAccountBlocked(false);
            userService.save(user);
            log.info("update-email-request: email updated + verified via Reoon power for userId='{}'", user.getId());
            return ResponseEntity.ok(ApiResponse.ok(new VerifyEmailNowResponse(true, null, null)));
        }
        if (power.outcome() == ReoonEmailService.PowerResult.Outcome.INVALID) {
            // Flag stays; the old email is untouched.
            log.info("update-email-request: new email '{}' flagged invalid by Reoon power (status='{}')", newEmail, power.status());
            throw ApiException.badRequest("EMAIL_INVALID",
                    power.reason() != null ? power.reason() : "Please enter a valid email address.");
        }
        // INCONCLUSIVE — no state change; the caller can retry.
        log.info("update-email-request: Reoon power inconclusive for new email '{}' (status='{}')", newEmail, power.status());
        return ResponseEntity.ok(ApiResponse.ok(
                new VerifyEmailNowResponse(false, true, power.reason())));
    }

    /**
     * POST /api/auth/verify-email-now — authenticated, MSport only.
     * Verifies the CALLER's stored email with Reoon POWER mode and sends
     * NO link. Power is used deliberately: QUICK mode does not check
     * individual inbox status (the Reoon docs say non-existing inboxes
     * from a good domain read "valid" in quick mode), so only power
     * proves the mailbox exists — which is what "verified with no link
     * sent" requires. Power can take a few seconds to over a minute; a
     * timeout or outage is INCONCLUSIVE, never an error — the frontend
     * offers a retry. Non-MSport requests get 404, same as
     * demo-login. No body — the caller's stored email is checked.
     */
    @PostMapping("/verify-email-now")
    public ResponseEntity<ApiResponse<VerifyEmailNowResponse>> verifyEmailNow(
            HttpServletRequest httpReq,
            HttpServletResponse res,
            @AuthenticationPrincipal User user) {
        // MSport only: every other skin gets 404 — the endpoint does not exist for them.
        if (!MsportOrigin.isMsport(httpReq)) throw ApiException.notFound("Not found");
        // /api/auth/** is permitAll, so an unauthenticated caller reaches here with a null principal.
        if (user == null) throw ApiException.unauthorized("AUTH_REQUIRED", "Please log in again.");
        // Already verified: no Reoon call, no credit spent.
        if (user.isEmailVerified()) {
            return ResponseEntity.ok(ApiResponse.ok(new VerifyEmailNowResponse(true, null, null)));
        }
        // Already flagged: same as the login path — no tokens, logout.
        if (user.isEmailInvalid()) {
            clearRefreshCookie(res);
            throw ApiException.unauthorized("EMAIL_INVALID",
                    "Your email address is invalid. Please update it to a valid email address.", user.getEmailVerificationDueAt());
        }
        if (!reoonEmailService.configured()) throw ApiException.badRequest("Reoon is not configured");

        var result = reoonEmailService.checkPower(user.getEmail().trim());
        if (result.outcome() == ReoonEmailService.PowerResult.Outcome.SAFE) {
            user.setEmailVerified(true);
            user.setEmailVerifiedAt(LocalDateTime.now());
            user.setEmailReoonChecked(true);
            user.setVerificationToken(null);
            // Verifying clears the deadline and restores a blocked
            // account (see verify-email) — the block existed only
            // because the email was unverified past its deadline.
            user.setEmailVerificationDueAt(null);
            user.setAccountBlocked(false);
            userService.save(user);
            log.info("verify-email-now: email verified via Reoon power for userId='{}'", user.getId());
            return ResponseEntity.ok(ApiResponse.ok(new VerifyEmailNowResponse(true, null, null)));
        }
        if (result.outcome() == ReoonEmailService.PowerResult.Outcome.INVALID) {
            user.setEmailInvalid(true);
            user.setEmailReoonChecked(true);
            userService.save(user);
            log.info("verify-email-now: email '{}' flagged invalid by Reoon power (status='{}')", user.getEmail(), result.status());
            clearRefreshCookie(res);
            throw ApiException.badRequest("EMAIL_INVALID",
                    result.reason() != null ? result.reason() : "Your email address is invalid. Please update it to a valid email address.");
        }
        // INCONCLUSIVE — no state change; the frontend offers a retry.
        log.info("verify-email-now: Reoon power inconclusive for userId='{}' (status='{}')", user.getId(), result.status());
        return ResponseEntity.ok(ApiResponse.ok(
                new VerifyEmailNowResponse(false, true, result.reason())));
    }

    // ── Password Reset ───────────────────────────────────────────────────

    @PostMapping("/request-password-reset")
    public ResponseEntity<ApiResponse<Map<String, String>>> requestPasswordReset(
            @RequestBody Map<String, String> req) {
        var email = req.get("email");
        if (email == null) throw ApiException.badRequest("Email is required");

        var user = userService.getByEmail(email);
        var token = UUID.randomUUID().toString();
        user.setResetToken(token);
        user.setResetTokenExpiresAt(LocalDateTime.now().plusHours(1));
        userService.save(user);

        smtpMailService.sendPasswordResetEmail(user.getEmail(), user.getFirstName(), user.getId(), token);
        log.info("request-password-reset: email sent to '{}'", email);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("message", "Password reset email sent")));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Map<String, String>>> resetPassword(
            @RequestBody Map<String, String> req) {
        var token = req.get("token");
        var userId = req.get("userId");
        var newPassword = req.get("newPassword");

        if (token == null || userId == null || newPassword == null)
            throw ApiException.badRequest("Token, userId, and newPassword are required");
        if (newPassword.length() < 6)
            throw ApiException.badRequest("Password must be at least 6 characters");

        var user = userService.getById(UUID.fromString(userId));
        if (!token.equals(user.getResetToken())) throw ApiException.badRequest("Invalid reset token");
        if (user.getResetTokenExpiresAt() == null || user.getResetTokenExpiresAt().isBefore(LocalDateTime.now()))
            throw ApiException.badRequest("Reset token has expired");

        userService.updatePassword(user, newPassword);
        user.setResetToken(null);
        user.setResetTokenExpiresAt(null);
        userService.save(user);
        log.info("reset-password: password reset for userId='{}'", userId);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("message", "Password reset successfully")));
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * CrownBet marker self-heal: an account that signs in (or refreshes
     * its session) from the exact CrownBet origin is a CrownBet account,
     * so stamp users.crown_bet if it is not set yet. This covers
     * accounts created on CrownBet before the column existed (they
     * registered with an email, so email == null cannot identify them)
     * the next time they use CrownBet — before they deposit, since a
     * deposit needs a live session. The flag scopes the 50%
     * first-deposit bonus in WalletService.credit, where gateway
     * webhooks arrive with no Origin to check. Non-essential write: a
     * failure never blocks login/refresh, the next CrownBet sign-in
     * stamps it instead. Other origins never set the flag.
     */
    private void stampCrownBetAccount(HttpServletRequest req, User user) {
        if (!MsportOrigin.isCrownBet(req) || user.isCrownBet()) return;
        user.setCrownBet(true);
        try {
            userService.save(user);
            log.info("crownBet marker stamped for userId='{}'", user.getId());
        } catch (Exception e) {
            user.setCrownBet(false);
            log.warn("crownBet marker could not be saved for userId='{}': {} — continuing without it",
                    user.getId(), e.getMessage());
        }
    }

    private AuthDtos.AuthResponse buildAuthResponse(User user, HttpServletResponse res) {
        var claims = Map.<String, Object>of(
                "role", user.getRole().name(),
                "userId", user.getId().toString(),
                "type", "access"
        );
        var accessToken = jwtService.generateAccessToken(user, claims);
        var refreshToken = jwtService.generateRefreshToken(user);

        var cookie = ResponseCookie.from("refreshToken", refreshToken)
                .httpOnly(true)
                // Cross-site frontend (megasportst.com → onrender.com):
                // the browser only sends this cookie on fetch calls when
                // it is SameSite=None; Secure. A plain Cookie defaults to
                // Lax and is never sent cross-site, so silent refresh
                // could never work — every expired session logged the
                // user out instead of refreshing.
                .secure(true)
                .sameSite("None")
                .path("/api/auth/refresh")
                .maxAge(Duration.ofDays(refreshExpiryDays))
                .build();
        res.addHeader("Set-Cookie", cookie.toString());

        return new AuthDtos.AuthResponse(accessToken, AuthDtos.UserDto.from(user), null, refreshToken);
    }

    private AuthDtos.AuthResponse buildAuthResponse(User user, HttpServletResponse res, Boolean refValid) {
        var response = buildAuthResponse(user, res);
        return new AuthDtos.AuthResponse(
                response.accessToken(), response.user(), refValid, response.refreshToken());
    }

    private String extractRefreshCookie(HttpServletRequest req) {
        if (req.getCookies() == null) return null;
        return Arrays.stream(req.getCookies())
                .filter(c -> "refreshToken".equals(c.getName()))
                .findFirst().map(Cookie::getValue).orElse(null);
    }

    private void clearRefreshCookie(HttpServletResponse res) {
        // Clear with the same attributes the cookie was set with, or the
        // browser ignores the clear and the stale cookie lingers.
        var cookie = ResponseCookie.from("refreshToken", "")
                .httpOnly(true)
                .secure(true)
                .sameSite("None")
                .path("/api/auth/refresh")
                .maxAge(0)
                .build();
        res.addHeader("Set-Cookie", cookie.toString());
    }
}