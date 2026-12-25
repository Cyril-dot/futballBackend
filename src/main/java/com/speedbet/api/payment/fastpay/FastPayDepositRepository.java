package com.speedbet.api.payment.fastpay;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface FastPayDepositRepository extends JpaRepository<FastPayDeposit, String> {

    /**
     * Background reconcile queue: uncredited rows still worth verifying
     * (pending, or failed — a late verified success still credits),
     * bounded by age so abandoned charges stop being polled.
     */
    List<FastPayDeposit> findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
            Collection<String> statuses, Instant createdAfter, Pageable pageable);
}
