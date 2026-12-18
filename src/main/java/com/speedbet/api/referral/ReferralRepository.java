package com.speedbet.api.referral;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReferralRepository extends JpaRepository<Referral, UUID> {

    /** MSport expiry job: remove a deleted account's referral row (as referred user). */
    @Modifying
    @Query("delete from Referral r where r.userId = :userId")
    void deleteByUserId(@Param("userId") UUID userId);

    Optional<Referral> findByUserId(UUID userId);

    /**
     * Same row as {@link #findByUserId(UUID)}, locked for update.
     * Attribution takes this lock BEFORE the ledger guard, so two
     * overlapping deliveries of one deposit (webhook + verify poll,
     * webhook retry) cannot both pass the guard before either commits
     * — that race is the 40-earned / 80-balance shape. The second
     * delivery waits, then re-reads the guard after the first lands
     * and skips. Same pattern as the wallet lock in WalletService.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Referral r WHERE r.userId = :userId")
    Optional<Referral> findByUserIdForUpdate(@Param("userId") UUID userId);

    List<Referral> findByLinkId(UUID linkId);

    @Query("SELECT r FROM Referral r WHERE r.linkId IN " +
            "(SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId)")
    List<Referral> findByAdminId(@Param("adminId") UUID adminId);

    @Query("SELECT COALESCE(SUM(r.lifetimeCommission),0) FROM Referral r WHERE r.linkId IN " +
            "(SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId)")
    BigDecimal totalCommissionByAdmin(@Param("adminId") UUID adminId);

    // Joins referrals → users so the admin dashboard gets full user info in one query
    @Query("""
        SELECT new com.speedbet.api.referral.ReferredUserDTO(
            u.id,
            u.firstName,
            u.lastName,
            u.email,
            u.phone,
            u.country,
            u.createdAt,
            r.lifetimeStake,
            r.lifetimeCommission,
            (SELECT COUNT(t.id)
             FROM com.speedbet.api.wallet.Transaction t, com.speedbet.api.wallet.Wallet w
             WHERE t.walletId = w.id
               AND w.userId = u.id
               AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
               AND t.status = 'COMPLETED'),
            (SELECT COALESCE(SUM(t.amount), 0)
             FROM com.speedbet.api.wallet.Transaction t, com.speedbet.api.wallet.Wallet w
             WHERE t.walletId = w.id
               AND w.userId = u.id
               AND t.kind = com.speedbet.api.wallet.TxKind.DEPOSIT
               AND t.status = 'COMPLETED')
        )
        FROM Referral r
        JOIN com.speedbet.api.user.User u ON u.id = r.userId
        WHERE r.linkId IN (
            SELECT l.id FROM ReferralLink l WHERE l.adminId = :adminId
        )
        ORDER BY u.createdAt DESC
    """)
    List<ReferredUserDTO> findReferredUserDTOsByAdminId(@Param("adminId") UUID adminId);
}