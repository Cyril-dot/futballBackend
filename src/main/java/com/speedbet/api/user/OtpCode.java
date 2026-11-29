package com.speedbet.api.user;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One emailed 6-digit verification code (MSport email-OTP flow). OTP
 * state lives here — NEVER on User: signup happens before the account
 * exists, and a code is single-use with its own expiry. Only the
 * SHA-256 hash of the code is stored; the plain code is never stored
 * or logged. A successful signup-purpose verification also issues a
 * short-lived one-time token (also hashed) that register must present
 * — the token is what proves the mailbox at account creation.
 */
@Entity
@Table(name = "email_otp_codes", indexes = {
        @Index(name = "idx_otp_email_purpose", columnList = "email, purpose"),
        @Index(name = "idx_otp_created", columnList = "created_at")
})
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class OtpCode {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Lowercased, trimmed address the code was sent to. */
    @Column(name = "email", nullable = false)
    private String email;

    /** Purpose: SIGNUP, VERIFY or UPDATE_EMAIL (see EmailOtpService.Purpose). */
    @Column(name = "purpose", nullable = false)
    private String purpose;

    /** SHA-256 hex of the 6-digit code. The plain code is never stored. */
    @Column(name = "code_hash", nullable = false)
    private String codeHash;

    /** The code stops working after this (10 minutes from send). */
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    /** Failed verify attempts against this code (max 5, then it is invalidated). */
    @Column(name = "attempts")
    private int attempts;

    /** True once the code was used (verified) or invalidated (too many attempts / superseded). */
    @Column(name = "used")
    private boolean used;

    /** Client IP that requested the code (rate limiting). Null when unknown. */
    @Column(name = "request_ip")
    private String requestIp;

    /** SHA-256 hex of the one-time signup token issued on a successful signup-purpose verify. Null otherwise. */
    @Column(name = "token_hash")
    private String tokenHash;

    /** The signup token stops working after this (10 minutes from issue). */
    @Column(name = "token_expires_at")
    private LocalDateTime tokenExpiresAt;

    /** True once the signup token has been consumed by a register call. */
    @Column(name = "token_used")
    private boolean tokenUsed;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
