package com.speedbet.api.payment.akwapay;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Store for in-flight AkwaPay intents.
 *
 * Rows live only while a payment is unsettled. A row is written when an
 * intent is created and deleted by the webhook handler the moment the
 * payment settles — this is a work queue, not an audit log. The permanent
 * record of a payment is the wallet transaction written by WalletService,
 * which is the thing you reconcile against.
 *
 * Settlement is webhook-first; since 2026-12-18 a bounded background
 * sweep also verifies recent rows so a lost webhook / dismissed
 * confirming screen can never strand a paid deposit. Credit still
 * dedupes on reference (409), so sweep + webhook cannot double-credit.
 */
public interface AkwaPayPendingIntentRepository
        extends JpaRepository<AkwaPayPendingIntent, String> {

    Optional<AkwaPayPendingIntent> findByIntentId(String intentId);

    /** Background reconcile queue, bounded by age (see AkwaPayController sweep). */
    List<AkwaPayPendingIntent> findByCreatedAtAfterOrderByCreatedAtAsc(
            Instant createdAfter, Pageable pageable);

    /** MSport expiry job: drop a deleted account's abandoned in-flight intents. */
    @Modifying
    @Query("delete from AkwaPayPendingIntent i where i.userId = :userId")
    void deleteByUserId(@Param("userId") UUID userId);
}
