package com.speedbet.api.payment.payteller;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PayTellerWebhookEventRepository extends JpaRepository<PayTellerWebhookEvent, String> {
}
