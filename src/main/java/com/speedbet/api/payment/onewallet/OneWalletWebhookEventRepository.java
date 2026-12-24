package com.speedbet.api.payment.onewallet;

import org.springframework.data.jpa.repository.JpaRepository;

public interface OneWalletWebhookEventRepository
        extends JpaRepository<OneWalletWebhookEvent, String> {
}
