package com.speedbet.api.payment.kevpay;

import org.springframework.data.jpa.repository.JpaRepository;

public interface KevPayWebhookEventRepository extends JpaRepository<KevPayWebhookEvent, String> {
}
