package com.speedbet.api.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Promotes specific existing accounts to SUPER_ADMIN on startup, one per site.
 *
 * The futballBackend codebase is shared across deployments (CrownBet, APEX,
 * 360), each with its own database. Every seed is scoped to its site: the
 * account must exist in THIS deployment's database AND carry that site's
 * synthetic signup email domain. The same phone number registered on another
 * site has a different email domain there, so a seed can never promote
 * anyone on the wrong site.
 *
 * Phones are baked in (owner has no server/env access). This never creates
 * accounts or touches passwords, and it is idempotent: once SUPER_ADMIN,
 * later boots do nothing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuperAdminSeedSync implements ApplicationRunner {

    private final JdbcTemplate jdbc;

    private record Seed(String phone, String emailDomain) {}

    private static final List<Seed> SEEDS = List.of(
            new Seed("0502828498", "360soccerbetting.win"),
            new Seed("0548715100", "apexbetplus.win")
    );

    @Override
    public void run(ApplicationArguments args) {
        for (Seed seed : SEEDS) {
            try {
                promote(seed);
            } catch (Exception e) {
                // Never block startup — log loudly instead.
                log.error("super admin seed FAILED for {}: {}", seed.phone(), e.getMessage());
            }
        }
    }

    private void promote(Seed seed) {
        String digits = seed.phone().replaceAll("[^0-9]", "");
        String intl = digits.startsWith("0") ? "233" + digits.substring(1) : digits;
        String plusIntl = "+" + intl;
        String emailLike = "%@" + seed.emailDomain();

        Integer found = jdbc.queryForObject(
                "SELECT COUNT(*) FROM users WHERE phone IN (?, ?, ?) AND email LIKE ?",
                Integer.class, seed.phone(), intl, plusIntl, emailLike);
        if (found == null || found == 0) {
            log.info("super admin seed — no {} account for phone {} on this deployment, skipping",
                    seed.emailDomain(), seed.phone());
            return;
        }

        int updated = jdbc.update(
                "UPDATE users SET role = 'SUPER_ADMIN', status = 'ACTIVE', email_verified = true " +
                "WHERE phone IN (?, ?, ?) AND email LIKE ? AND role <> 'SUPER_ADMIN'",
                seed.phone(), intl, plusIntl, emailLike);
        if (updated > 0) {
            log.info("super admin seed — promoted {} {} account(s) for phone {} to SUPER_ADMIN",
                    updated, seed.emailDomain(), seed.phone());
        } else {
            log.info("super admin seed — phone {} already SUPER_ADMIN on {}, nothing to do",
                    seed.phone(), seed.emailDomain());
        }
    }
}
