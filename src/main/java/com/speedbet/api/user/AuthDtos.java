package com.speedbet.api.user;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public class AuthDtos {

    /**
     * Registration. Email is optional at the DTO level because CrownBet
     * accounts are phone-only (no email field at all); AuthController
     * still requires a valid email for every other origin, exactly as
     * before. {@code @Email} alone passes when the field is absent/null.
     * {@code referralCode} is the CrownBet frontend's name for the same
     * code older clients send as {@code ref} — either is accepted.
     */
    public record RegisterRequest(
            @Email(message = "Valid email required") String email,
            @NotBlank @Size(min = 6, message = "Password must be at least 6 characters") String password,
            @NotBlank String firstName,
            @NotBlank String lastName,
            String phone,
            String country,
            String ref,
            /** One-time token issued by POST /api/auth/verify-otp (purpose signup). Required on MSport when OTP verification is on. Never required on CrownBet (phone-only accounts). */
            String otpToken,
            /** Alias for {@code ref} sent by the CrownBet frontend. */
            String referralCode
    ) {}

    /**
     * Login accepts an email OR a phone number. `identifier` is the typed
     * value; `email` is kept so older clients that only send email keep
     * working (the controller falls back to it when identifier is absent).
     * No @Email here — it would reject phone numbers with a 400.
     */
    public record LoginRequest(
            String identifier,
            String email,
            @NotBlank String password,
            /** Phone-number alias: clients may send the typed phone here instead of identifier/email. All three are accepted. */
            String phone
    ) {}

    public record AuthResponse(
            String accessToken,
            String tokenType,
            UserDto user,
            boolean mustSetup2fa,
            // Register-only: null unless a referral code was supplied. False
            // means the code was unrecognised, expired, deactivated, or the
            // user's own (self-referral) — registration still succeeded, just
            // without attribution. Omitted from JSON when null (NON_NULL).
            Boolean refValid,
            // Long-lived (30-day) refresh token, also set as an httpOnly
            // cookie. Returned in the body too because the frontend is
            // cross-site (crownnbet.site -> onrender.com) and browsers
            // that block third-party cookies never send the cookie back,
            // which logged users out every time the 30-minute access
            // token expired. The client stores it in localStorage and
            // presents it to POST /api/auth/refresh; each refresh rotates it.
            String refreshToken
    ) {
        public AuthResponse(String accessToken, UserDto user) {
            this(accessToken, "Bearer", user, false, null, null);
        }

        public AuthResponse(String accessToken, UserDto user, Boolean refValid) {
            this(accessToken, "Bearer", user, false, refValid, null);
        }

        public AuthResponse(String accessToken, UserDto user, Boolean refValid, String refreshToken) {
            this(accessToken, "Bearer", user, false, refValid, refreshToken);
        }

        public AuthResponse withMustSetup2fa(boolean value) {
            return new AuthResponse(accessToken, tokenType, user, value, refValid, refreshToken);
        }
    }

    /** Refresh presented in the body when the cross-site cookie is blocked. */
    public record RefreshRequest(String refreshToken) {}

    public record UserDto(
            String id,
            String email,
            String firstName,
            String lastName,
            String phone,
            String country,
            String role,
            String themePreference,
            boolean emailVerified,
            boolean emailInvalid,
            // MSport only: the 24h email-verification deadline (null once
            // verified, and for staff / non-MSport accounts). The frontend
            // shows the countdown from this value.
            LocalDateTime emailVerificationDueAt
    ) {
        public static UserDto from(User u) {
            return new UserDto(
                    u.getId().toString(),
                    u.getEmail(),
                    u.getFirstName(),
                    u.getLastName(),
                    u.getPhone(),
                    u.getCountry(),
                    u.getRole().name(),
                    u.getThemePreference(),
                    u.isEmailVerified(),
                    u.isEmailInvalid(),
                    u.getEmailVerificationDueAt()
            );
        }
    }

    public record UpdateProfileRequest(
            String firstName,
            String lastName,
            String phone,
            String country,
            String themePreference
    ) {}

    public record DemoLoginRequest(String role) {}
}