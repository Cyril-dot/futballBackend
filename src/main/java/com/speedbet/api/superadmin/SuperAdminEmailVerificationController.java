package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiResponse;
import com.speedbet.api.user.EmailOtpService;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRepository;
import com.speedbet.api.user.UserService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Super-admin manual email verification (secured by the
 * /api/super-admin/** hasRole SUPER_ADMIN rule, same as the Reoon
 * settings controller). The super admin can see every unverified
 * account and send it a verification code — but the admin cannot
 * verify on the user's behalf, because the proof is receipt: the user
 * enters the emailed 6-digit code on their next login (POST
 * /api/auth/verify-otp, purpose verify). A fake mail simply never
 * receives a code, so it can never be verified this way. Only when
 * OTP verification is NOT configured (SMTP switch off or no
 * credentials) does the button mark the account verified directly —
 * there is no checker to ask, and the super admin's manual override
 * must still work while the system is off.
 *
 * GET /api/super-admin/users/unverified — unverified accounts,
 * newest first, paginated (page 0-based, size clamped to 1..100).
 * POST /api/super-admin/users/{userId}/verify-email — send a code to
 * the account's stored email (or mark it verified directly while the
 * system is off). Idempotent — sending to an already-verified account
 * is a 200 with no code sent, not an error.
 */
@RestController
@RequestMapping("/api/super-admin/users")
@RequiredArgsConstructor
public class SuperAdminEmailVerificationController {

    private static final Logger log = LoggerFactory.getLogger(SuperAdminEmailVerificationController.class);

    private final UserService userService;
    private final UserRepository userRepo;
    private final EmailOtpService emailOtpService;

    /** One row of the unverified list. {@code name} falls back to the email when no name is stored. */
    public record UnverifiedUserDto(
            UUID id,
            String email,
            String name,
            LocalDateTime createdAt,
            boolean emailInvalid,
            LocalDateTime emailVerificationDueAt) {
    }

    /** Verification state returned after a manual verify. */
    public record VerificationStateDto(
            UUID id,
            String email,
            boolean emailVerified,
            LocalDateTime emailVerifiedAt,
            boolean emailInvalid,
            boolean accountBlocked,
            LocalDateTime emailVerificationDueAt) {
    }

    /** Outcome returned after a manual verify: the code was sent to this address — the user enters it on next login. */
    public record ManualVerifySent(boolean sent, String email) {
    }

    @GetMapping("/unverified")
    public ResponseEntity<ApiResponse<Page<UnverifiedUserDto>>> unverified(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        Page<UnverifiedUserDto> result = userRepo
                .findByEmailVerifiedFalse(PageRequest.of(
                        safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt")))
                .map(this::toUnverifiedDto);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    @PostMapping("/{userId}/verify-email")
    public ResponseEntity<ApiResponse<Object>> verifyEmail(
            HttpServletRequest httpReq, @PathVariable UUID userId) {
        User user = userService.getById(userId);
        // Already verified: no code sent.
        if (user.isEmailVerified()) {
            return ResponseEntity.ok(ApiResponse.<Object>ok(toStateDto(user), "Email verified."));
        }
        if (emailOtpService.configured()) {
            // OTP is on: send the code to the stored email. The user
            // proves receipt by entering it on their next login — the
            // admin cannot verify on their behalf. A fake mail never
            // receives a code, so it can never be verified this way.
            // Rate limits and Gmail failures surface as 429 / 502 with
            // the mapped reason, so the panel shows what actually
            // happened instead of a silent failure.
            var outcome = emailOtpService.sendCode(
                    user.getEmail().trim(), EmailOtpService.Purpose.VERIFY,
                    EmailOtpService.clientIp(httpReq));
            log.info("super-admin manual verify: code sent userId='{}' email='{}'",
                    userId, user.getEmail());
            return ResponseEntity.ok(ApiResponse.<Object>ok(
                    new ManualVerifySent(outcome.sent(), outcome.email()),
                    "Verification code sent to " + outcome.email() + "."));
        }
        // OTP verification is not configured (SMTP switch off or no
        // credentials): there is no checker to ask, so the super
        // admin's manual override marks the account verified directly,
        // as before.
        markVerified(user);
        log.info("super-admin manual verify: userId='{}' email='{}' verified by hand (SMTP off)",
                userId, user.getEmail());
        return ResponseEntity.ok(ApiResponse.<Object>ok(toStateDto(user), "Email verified."));
    }

    private void markVerified(User user) {
        user.setEmailVerified(true);
        user.setEmailVerifiedAt(LocalDateTime.now());
        user.setVerificationToken(null);
        user.setEmailInvalid(false);
        // Same restore as the OTP verify flow: the deadline is cleared
        // and a block is lifted — a verified account has nothing
        // pending. The pendingEmail (if any) is left alone: manual
        // verification proves the CURRENT address, and the update-email
        // flow still owns the new one.
        user.setEmailVerificationDueAt(null);
        user.setAccountBlocked(false);
        userService.save(user);
    }

    private UnverifiedUserDto toUnverifiedDto(User user) {
        String name = ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                + (user.getLastName() == null ? "" : user.getLastName())).trim();
        if (name.isBlank()) name = user.getEmail();
        return new UnverifiedUserDto(
                user.getId(),
                user.getEmail(),
                name,
                user.getCreatedAt(),
                user.isEmailInvalid(),
                user.getEmailVerificationDueAt());
    }

    private VerificationStateDto toStateDto(User user) {
        return new VerificationStateDto(
                user.getId(),
                user.getEmail(),
                user.isEmailVerified(),
                user.getEmailVerifiedAt(),
                user.isEmailInvalid(),
                user.isAccountBlocked(),
                user.getEmailVerificationDueAt());
    }
}
