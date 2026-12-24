package com.speedbet.api.payment.onewallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.superadmin.DepositPauseService;
import com.speedbet.api.superadmin.GhanaGatewayService;
import com.speedbet.api.superadmin.OneWalletSettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Credit-once: a re-queried succeeded intent credits the confirmed
 * merchant_amount (fee on top, excess rule can only lower it) exactly
 * once per reference, however many times webhook/poll/reconcile apply
 * it; unknown and amount-mismatch states never credit.
 */
class OneWalletCreditOnceTest {

    private WalletService walletService;
    private ReferralService referralService;
    private OneWalletService service;
    private OneWalletDeposit deposit;

    @BeforeEach
    void setup() {
        walletService = mock(WalletService.class);
        referralService = mock(ReferralService.class);
        service = new OneWalletService(
                mock(OneWalletSettingsService.class),
                mock(GhanaGatewayService.class),
                mock(DepositPauseService.class),
                mock(OneWalletClient.class),
                mock(OneWalletDepositRepository.class),
                mock(OneWalletWebhookEventRepository.class),
                walletService,
                referralService,
                mock(PlatformSettingsService.class),
                new ObjectMapper());

        deposit = new OneWalletDeposit();
        deposit.setReference("msow-testref");
        deposit.setUserId(UUID.randomUUID());
        deposit.setIdempotencyKey(UUID.randomUUID().toString());
        deposit.setCurrency("GHS");
        deposit.setMethod("mobile_money");
        deposit.setNetwork("MTN");
        deposit.setPhone("233244123456");
        deposit.setRequestedMinor(10000L); // GH\u20b5100.00
        deposit.setStatus("pending");
        deposit.setCreatedAt(Instant.now());
        deposit.setUpdatedAt(Instant.now());
    }

    private Map<String, Object> succeededIntent(long merchantMinor) {
        return Map.of(
                "id", "pi_test",
                "status", "succeeded",
                "reference", "msow-testref",
                "currency", "GHS",
                "amount", merchantMinor + 200L,
                "merchant_amount", merchantMinor,
                "fee_charged_to_customer", 200L);
    }

    @Test
    void succeededCreditsMerchantAmountOnce() {
        service.applyConfirmedIntent(deposit, succeededIntent(10000L));
        // Webhook redelivery + poll + reconcile all re-apply the same intent.
        service.applyConfirmedIntent(deposit, succeededIntent(10000L));
        service.applyConfirmedIntent(deposit, succeededIntent(10000L));

        ArgumentCaptor<BigDecimal> amount = ArgumentCaptor.forClass(BigDecimal.class);
        verify(walletService, times(1)).credit(
                eq(deposit.getUserId()), amount.capture(),
                eq(TxKind.DEPOSIT), eq("msow-testref"), any());
        assertThat(amount.getValue()).isEqualByComparingTo("100.00");
        assertThat(deposit.isCredited()).isTrue();
        assertThat(deposit.getStatus()).isEqualTo("succeeded");
        verify(referralService, times(1)).attributeCommission(
                eq(deposit.getUserId()), any(), eq("msow-testref"));
    }

    @Test
    void excessFeeRuleCreditsLowerConfirmedAmount() {
        // Alternate route: requested 10000, confirmed credit 9843.
        service.applyConfirmedIntent(deposit, succeededIntent(9843L));
        ArgumentCaptor<BigDecimal> amount = ArgumentCaptor.forClass(BigDecimal.class);
        verify(walletService, times(1)).credit(
                eq(deposit.getUserId()), amount.capture(),
                eq(TxKind.DEPOSIT), eq("msow-testref"), any());
        assertThat(amount.getValue()).isEqualByComparingTo("98.43");
    }

    @Test
    void racingDuplicateCredit409IsSwallowed() {
        when(walletService.credit(any(), any(), any(), any(), any()))
                .thenThrow(new ApiException("Transaction already processed: msow-testref",
                        HttpStatus.CONFLICT));
        service.applyConfirmedIntent(deposit, succeededIntent(10000L));
        assertThat(deposit.isCredited()).isTrue();
        assertThat(deposit.getStatus()).isEqualTo("succeeded");
    }

    @Test
    void unknownNeverCredits() {
        service.applyConfirmedIntent(deposit, Map.of(
                "id", "pi_test", "status", "unknown",
                "reference", "msow-testref", "currency", "GHS",
                "merchant_amount", 10000L));
        assertThat(deposit.getStatus()).isEqualTo("unknown");
        assertThat(deposit.isCredited()).isFalse();
        verify(walletService, times(0)).credit(any(), any(), any(), any(), any());
    }

    @Test
    void merchantAmountAboveRequestedGoesToManualReview() {
        service.applyConfirmedIntent(deposit, succeededIntent(15000L));
        assertThat(deposit.getStatus()).isEqualTo("manual_review");
        assertThat(deposit.isCredited()).isFalse();
        verify(walletService, times(0)).credit(any(), any(), any(), any(), any());
    }

    @Test
    void failedRecordsProviderReasonAndNeverCredits() {
        service.applyConfirmedIntent(deposit, Map.of(
                "id", "pi_test", "status", "failed",
                "reference", "msow-testref", "currency", "GHS",
                "failure_code", "customer_declined",
                "failure_reason", "The prompt was declined."));
        assertThat(deposit.getStatus()).isEqualTo("failed");
        assertThat(deposit.getFailureCode()).isEqualTo("customer_declined");
        assertThat(deposit.getFailureReason()).isEqualTo("The prompt was declined.");
        verify(walletService, times(0)).credit(any(), any(), any(), any(), any());
    }
}
