package com.speedbet.api.payment.payteller;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PayTellerDepositRepository extends JpaRepository<PayTellerDeposit, String> {

    Optional<PayTellerDeposit> findByProviderPaymentId(String providerPaymentId);

    /**
     * The confirm once-guard: only the caller that flips
     * quoted -> submitting may POST the private pay URL, so double
     * taps / retries / parallel requests can never double-charge.
     * Returns 1 for the winner, 0 for everyone else.
     */
    @Modifying
    @Transactional
    @Query("update PayTellerDeposit d set d.state = 'submitting', d.updatedAt = :now "
            + "where d.reference = :reference and d.state = 'quoted' and d.status = 'pending'")
    int claimForSubmit(@Param("reference") String reference, @Param("now") Instant now);

    /**
     * Cancel is quoted-only (no prompt sent yet) and atomic against a
     * racing confirm: whichever conditional update lands first wins.
     * Clears the private URLs. Returns 1 when this call cancelled it.
     */
    @Modifying
    @Transactional
    @Query("update PayTellerDeposit d set d.state = 'cancelled', d.status = 'failed', "
            + "d.directStatusUrlEncrypted = null, d.directPayUrlEncrypted = null, "
            + "d.directSmsUrlEncrypted = null, d.updatedAt = :now "
            + "where d.reference = :reference and d.state = 'quoted' and d.status = 'pending'")
    int cancelIfQuoted(@Param("reference") String reference, @Param("now") Instant now);

    /**
     * Background reconcile queue: uncredited rows still worth polling
     * (pending, or failed — a late verified success still credits),
     * bounded by age so abandoned payments stop being polled.
     */
    List<PayTellerDeposit> findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
            Collection<String> statuses, Instant createdAfter, Pageable pageable);
}
