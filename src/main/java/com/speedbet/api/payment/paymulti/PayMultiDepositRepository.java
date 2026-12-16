package com.speedbet.api.payment.paymulti;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PayMultiDepositRepository extends JpaRepository<PayMultiDeposit, String> {

    Optional<PayMultiDeposit> findByPaymentId(String paymentId);
}
