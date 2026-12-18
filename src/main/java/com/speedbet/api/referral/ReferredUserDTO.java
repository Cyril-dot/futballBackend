package com.speedbet.api.referral;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record ReferredUserDTO(
        UUID userId,
        String firstName,
        String lastName,
        String email,
        String phone,
        String country,
        LocalDateTime joinedAt,
        BigDecimal lifetimeStake,
        BigDecimal lifetimeCommission,
        Long depositCount,
        BigDecimal totalDeposited
) {
    public String fullName() {
        String name = ((firstName == null ? "" : firstName) + " "
                + (lastName == null ? "" : lastName)).trim();
        if (!name.isEmpty()) return name;
        if (phone != null && !phone.isBlank()) return phone;
        return email == null ? "" : email;
    }
}