package com.speedbet.api.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * CrownBet accounts are phone-only, so {@code users.email} must accept
 * NULL. The entity no longer declares it NOT NULL, but the live column
 * was created with NOT NULL and Hibernate's ddl-auto=update never drops
 * an existing constraint — without this, every phone-only registration
 * would fail at insert. Same startup-DDL pattern as
 * TransactionKindConstraintSync / CommissionLedgerSchemaInitializer
 * (Flyway is disabled in this service), so the change applies itself
 * on deploy with no manual SQL.
 *
 * DROP NOT NULL is a no-op when the column is already nullable, so
 * running it on every boot is safe. The unique constraint on email is
 * untouched: Postgres allows many NULLs under it, so phone-only
 * accounts never collide with each other or with email accounts.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UsersEmailNullableSync {

    private final JdbcTemplate jdbc;

    @jakarta.annotation.PostConstruct
    public void dropEmailNotNull() {
        try {
            jdbc.execute("ALTER TABLE users ALTER COLUMN email DROP NOT NULL");
            log.info("users.email NOT NULL dropped (phone-only CrownBet accounts)");
        } catch (Exception e) {
            // Never block startup — log loudly instead. On a fresh
            // database Hibernate creates the column nullable from the
            // entity, so a failure there (table not created yet) is
            // harmless; on the live database a failure means phone-only
            // registrations will be rejected at insert until fixed.
            log.error("FAILED to drop NOT NULL on users.email — phone-only "
                    + "registrations may be rejected: {}", e.getMessage());
        }
    }
}
