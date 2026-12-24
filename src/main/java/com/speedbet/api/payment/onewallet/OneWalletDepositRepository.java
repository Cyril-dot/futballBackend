package com.speedbet.api.payment.onewallet;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OneWalletDepositRepository extends JpaRepository<OneWalletDeposit, String> {

    Optional<OneWalletDeposit> findByIntentId(String intentId);

    /**
     * Background reconcile queue: uncredited rows still worth
     * re-querying (pending / unknown / manual_review — never failed,
     * which is terminal provider-side), bounded by age so abandoned
     * attempts stop being polled.
     */
    List<OneWalletDeposit> findByCreditedFalseAndStatusInAndCreatedAtAfterOrderByCreatedAtAsc(
            Collection<String> statuses, Instant createdAfter, Pageable pageable);
}
