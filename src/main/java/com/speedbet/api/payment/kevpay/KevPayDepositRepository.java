package com.speedbet.api.payment.kevpay;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface KevPayDepositRepository extends JpaRepository<KevPayDeposit, String> {

    Optional<KevPayDeposit> findByIntentId(String intentId);

    /**
     * Background reconcile queue: uncredited rows still worth polling
     * (pending, or failed — a late verified success still credits),
     * bounded by age so abandoned intents stop being polled.
     */
    List<KevPayDeposit> findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
            Collection<String> statuses, Instant createdAfter, Pageable pageable);
}
