package com.speedbet.api.payment.paygate;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PayGatePendingIntentRepository extends JpaRepository<PayGatePendingIntent, String> {

    /** Webhook match: the intent PayGate created under this id. */
    Optional<PayGatePendingIntent> findFirstByPaygateId(String paygateId);

    /** Super-admin safety net: everything still open, newest first. */
    List<PayGatePendingIntent> findTop100ByStatusInOrderByCreatedAtDesc(Collection<String> statuses);
}
