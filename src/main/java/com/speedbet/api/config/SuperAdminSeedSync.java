package com.speedbet.api.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Promotes one existing account to SUPER_ADMIN on startup, gated by the
 * SEED_SUPER_ADMIN_PHONE env var. The futballBackend codebase is shared
 * across deployments (CrownBet, APEX, 360), so this only fires on the
 * deployment where the env var is set. No-op everywhere else.
 *
 * The account must already exist (registered normally); this only flips
 * role/status/verified. It never creates accounts or touches passwords.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuperAdminSeedSync implements ApplicationRunner {

    private final JdbcTemplate jdbc;

    @Value("${SEED_SUPER_ADMIN_PHONE:}")
    private String seedPhone;

    @Override
    public void run(ApplicationArguments args) {
        try {
            if (seedPhone == null || seedPhone.isBlank()) return;
            String phone = seedPhone.trim();
            String intl = phone.startsWith("0") ? "233" + phone.substring(1) : phone;

            Integer found = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM users WHERE phone IN (?, ?)",
                    Integer.class, phone, intl);
            if (found == null || found == 0) {
                log.warn("super admin seed — no user found for phone {}, nothing promoted", phone);
                return;
            }

            int updated = jdbc.update(
                    "UPDATE users SET role = 'SUPER_ADMIN', status = 'ACTIVE', email_verified = true " +
                    "WHERE phone IN (?, ?) AND role <> 'SUPER_ADMIN'",
                    phone, intl);
            if (updated > 0) {
                log.info("super admin seed — promoted {} account(s) for phone {} to SUPER_ADMIN", updated, phone);
            } else {
                log.info("super admin seed — phone {} already SUPER_ADMIN, nothing to do", phone);
            }
        } catch (Exception e) {
            // Never block startup — log loudly instead.
            log.error("super admin seed FAILED: {}", e.getMessage());
        }
    }
}
