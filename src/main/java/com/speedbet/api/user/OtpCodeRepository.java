package com.speedbet.api.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OtpCodeRepository extends JpaRepository<OtpCode, UUID> {

    Optional<OtpCode> findTopByEmailAndPurposeOrderByCreatedAtDesc(String email, String purpose);

    List<OtpCode> findByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(String email, String purpose);

    long countByEmailAndPurposeAndCreatedAtAfter(String email, String purpose, LocalDateTime since);

    long countByRequestIpAndCreatedAtAfter(String requestIp, LocalDateTime since);

    Optional<OtpCode> findTopByEmailAndPurposeAndTokenHashOrderByCreatedAtDesc(
            String email, String purpose, String tokenHash);
}
