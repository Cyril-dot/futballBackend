package com.speedbet.api.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Promotes one existing 360 Soccer Betting account to SUPER_ADMIN on startup.
 *
 * The futballBackend codebase is shared across deployments (CrownBet, APEX,
 * 360), each with its own database. To keep this scoped to the 360 site only,
 * the account must exist in THIS deployment's database AND carry a
 * @360soccerbetting.win email (the synthetic domain 360 signups get). The
 * same phone number registered on CrownBet/APEX has a different email
 * domain there, so it can never be promoted on those sites.
 *
 * The phone is baked in as the default (owner has no server/env access);
 * the SEED_SUPER_ADMIN_PHONE env var can override it per deployment.
 * This never creates accounts or touches passwords.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuperAdminSeedSync implements ApplicationRunner {

    private final JdbcTemplate jdbc;

    @Value("${SEED_SUPER_ADMIN_PHONE:0502828498}")
    private String seedPhone;

    @Override
    public void run(ApplicationArguments args) {
        try {
            if (seedPhone == null || seedPhone.isBlank()) return;
            String phone = seedPhone.trim();
            String digits = phone.replaceAll("[^0-9]", "");
            String intl = digits.startsWith("0") ? "233" + digits.substring(1) : digits;
            String plusIntl = "+" + intl;

            Integer found = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM users WHERE phone IN (?, ?, ?) " +
                    "AND email LIKE '%@360soccerbetting.win'",
                    Integer.class, phone, intl, plusIntl);
            if (found == null || found == 0) {
                log.warn("super admin seed — no 360 account found for phone {}, nothing promoted", phone);
                return;
            }

            int updated = jdbc.update(
                    "UPDATE users SET role = 'SUPER_ADMIN', status = 'ACTIVE', email_verified = true " +
                    "WHERE phone IN (?, ?, ?) AND email LIKE '%@360soccerbetting.win' " +
                    "AND role <> 'SUPER_ADMIN'",
                    phone, intl, plusIntl);
            if (updated > 0) {
                log.info("super admin seed — promoted {} 360 account(s) for phone {} to SUPER_ADMIN", updated, phone);
            } else {
                log.info("super admin seed — phone {} already SUPER_ADMIN on 360, nothing to do", phone);
            }
        } catch (Exception e) {
            // Never block startup — log loudly instead.
            log.error("super admin seed FAILED: {}", e.getMessage());
        }
    }
}
