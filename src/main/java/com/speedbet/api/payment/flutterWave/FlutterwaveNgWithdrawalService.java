package com.speedbet.api.payment.flutterWave;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.superadmin.FlutterwaveSettingsService;
import com.speedbet.api.superadmin.PlatformSettingsService;
import com.speedbet.api.user.User;
import com.speedbet.api.wallet.Transaction;
import com.speedbet.api.wallet.TransactionRepository;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.Wallet;
import com.speedbet.api.wallet.WalletRepository;
import com.speedbet.api.wallet.WithdrawalDto;
import com.speedbet.api.wallet.WithdrawalRequestDto;
import com.speedbet.api.wallet.WithdrawalRequestRepository;
import com.speedbet.api.wallet.WithdrawalService;
import com.speedbet.api.wallet.WithdrawalStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Nigerian Naira bank withdrawals via Flutterwave v3 POST /v3/transfers.
 *
 * Flow (amounts in MAJOR units — ₦2,000 is sent as 2000):
 *
 *   1. Verify-first: GET /v3/accounts/resolve confirms the 10-digit NUBAN
 *      belongs to the chosen bank and returns the account name. The name
 *      the money goes to always comes from Flutterwave, never from the
 *      request body — a caller cannot rename the destination.
 *   2. Hold: the existing WithdrawalService.submitRequest debits the
 *      wallet (WITHDRAW_HOLD) and creates a PENDING request with
 *      method "ng_bank", currency "NGN", accountNumber = NUBAN,
 *      accountName = resolved name, network = bank code. The one-pending-
 *      withdrawal rule and the balance check come free with it.
 *   3. Dispatch: POST /v3/transfers with reference "SPB-NGW-{requestId}".
 *      The reference is derived from the request id, so dispatching the
 *      same request twice can never create a second transfer — the
 *      provider answers a duplicate reference with the original transfer.
 *   4. Outcome:
 *        accepted  -> the request is SETTLED with the provider transfer
 *                     id in the note, and the hold tx becomes WITHDRAW.
 *        declined  -> the provider refused BEFORE any money moved, so
 *                     the hold is released back to the wallet
 *                     (WITHDRAW_RELEASE) and the request is FAILED.
 *                     This is deliberately different from the manual
 *                     flow's no-refund rule for admin-rejected requests:
 *                     there the admin already actioned the payout, here
 *                     Flutterwave itself declined and nothing left.
 *        uncertain -> the POST timed out or the connection dropped, so
 *                     the transfer may or may not exist. The hold STAYS,
 *                     the request stays PENDING with a note naming the
 *                     reference, and the caller gets a 502. NEVER
 *                     re-send with a new reference — check the reference
 *                     in the Flutterwave dashboard first.
 *
 * The Flutterwave balance funds the transfer (like every automated
 * payout, the provider account must hold the funds); the wallet debit
 * mirrors the dispatch. Transfers are asynchronous at the bank — a
 * successful POST means Flutterwave accepted the instruction, not that
 * the beneficiary bank has credited it. The transfer id is recorded on
 * the request so a later failure can be traced from the dashboard.
 *
 * The secret key resolves stored-else-env per call (panel save applies
 * without restart). The bank list for the picker already exists at
 * GET /api/wallet/deposit/flutterwave/ng-ussd/banks — no new endpoint.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FlutterwaveNgWithdrawalService {

    private static final Duration RESOLVE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration TRANSFER_TIMEOUT = Duration.ofSeconds(20);

    private final WithdrawalService withdrawalService;
    private final WithdrawalRequestRepository withdrawalRepo;
    private final WalletRepository walletRepo;
    private final TransactionRepository txRepo;
    private final EntityManager em;
    private final TransactionTemplate txTemplate;
    private final WebClient.Builder webClientBuilder;
    private final FlutterwaveSettingsService flutterwaveSettings;
    private final PlatformSettingsService platformSettings;

    @Value("${app.flutterwave.base-url}")
    private String baseUrl;

    @Value("${app.flutterwave.secret-key:}")
    private String envSecretKey;

    /** Env default for the NGN min withdrawal, kept so an env-set value still seeds the row. */
    @Value("${app.platform.min-deposit-amount-ngn:2000}")
    private BigDecimal minWithdrawalDefault;

    /** The NGN min withdrawal for this call: the platform row when set, else the env default (₦2,000). */
    private BigDecimal minWithdrawalNgn() {
        var stored = platformSettings.current().getMinDepositNgn();
        return stored != null ? stored : minWithdrawalDefault;
    }

    /** One transfer attempt: accepted (with the provider transfer id), definitively declined, or unknown. */
    private record TransferOutcome(OutcomeKind kind, String transferId, String detail) {
    }

    private enum OutcomeKind { ACCEPTED, DECLINED, UNCERTAIN }

    /**
     * Sends ₦amount to the given bank account. Returns the settled
     * withdrawal on success; throws a distinct ApiException otherwise
     * (FLUTTERWAVE_NOT_CONFIGURED / ACCOUNT_UNRESOLVED / REJECTED /
     * UNREACHABLE — see the class doc for what each outcome does to the
     * held funds). The KYC gate lives in the controller, same as the
     * manual withdrawal endpoint.
     */
    public WithdrawalDto withdraw(User user, BigDecimal amount, String bankCode, String accountNumber) {
        if (amount == null) throw ApiException.badRequest("Amount is required");
        var min = minWithdrawalNgn();
        if (amount.compareTo(min) < 0) {
            throw ApiException.badRequest("Minimum withdrawal is NGN " + min.toPlainString());
        }
        if (bankCode == null || bankCode.isBlank()) {
            throw ApiException.badRequest("Bank is required. Call GET /api/wallet/deposit/flutterwave/ng-ussd/banks for the list.");
        }
        if (accountNumber == null || !accountNumber.matches("\\d{10}")) {
            throw ApiException.badRequest("Account number must be the 10-digit NUBAN.");
        }

        String secretKey = flutterwaveSettings.resolvedSecretKey();
        if (secretKey == null || secretKey.isBlank()) secretKey = envSecretKey == null ? "" : envSecretKey.trim();
        if (secretKey.isBlank()) {
            throw ApiException.badRequest("FLUTTERWAVE_NOT_CONFIGURED",
                    "Bank withdrawals are not configured yet — the super admin needs to save the Flutterwave secret key first.");
        }

        // 1. Verify-first: the provider confirms the account and names its owner.
        String accountName = resolveAccountName(accountNumber, bankCode, secretKey);

        // 2. Hold: debit + PENDING request, via the existing withdrawal flow.
        var dto = new WithdrawalRequestDto();
        dto.setAmount(amount);
        dto.setCurrency("NGN");
        dto.setMethod("ng_bank");
        dto.setAccountNumber(accountNumber);
        dto.setAccountName(accountName);
        dto.setNetwork(bankCode);
        WithdrawalDto created = withdrawalService.submitRequest(user.getId(), dto);
        UUID requestId = created.getId();
        String reference = "SPB-NGW-" + requestId;
        log.info("ng withdrawal: userId='{}' amount={} bankCode='{}' account='****{}' requestId='{}' reference='{}'",
                user.getId(), amount, bankCode,
                accountNumber.substring(accountNumber.length() - 4), requestId, reference);

        // 3. Dispatch with the request-derived reference (idempotent by construction).
        TransferOutcome outcome = createTransfer(secretKey, bankCode, accountNumber, amount, reference);

        // 4. Settle, release, or hold for review — see the class doc.
        switch (outcome.kind()) {
            case ACCEPTED -> {
                return settleAsSent(requestId, outcome.transferId(), reference);
            }
            case DECLINED -> {
                releaseAndFail(requestId, "Provider declined the transfer: " + outcome.detail());
                throw ApiException.badRequest("FLUTTERWAVE_REJECTED",
                        "The bank transfer was declined (" + outcome.detail() + "). "
                                + "No money was sent and the held amount was released back to your wallet.");
            }
            case UNCERTAIN -> {
                markUncertain(requestId, reference);
                throw new ApiException(
                        "The bank transfer could not be confirmed — it may or may not have been sent. "
                                + "The withdrawal is held for review; do not re-send.",
                        HttpStatus.BAD_GATEWAY, "FLUTTERWAVE_UNREACHABLE");
            }
            // Unreachable — every OutcomeKind is covered above — but the
            // compiler cannot prove an exhaustive enum switch returns.
            default -> throw new IllegalStateException("Unknown transfer outcome: " + outcome.kind());
        }
    }

    // ─── Provider calls ─────────────────────────────────────────────────────

    /**
     * GET /v3/accounts/resolve — confirms the NUBAN belongs to the bank
     * and returns the account name. A failed resolve throws
     * FLUTTERWAVE_ACCOUNT_UNRESOLVED (bad account/bank) or a 502
     * FLUTTERWAVE_UNREACHABLE (provider down). No money has moved at
     * this point, so either failure is safe.
     */
    @SuppressWarnings("unchecked")
    public String resolveAccountName(String accountNumber, String bankCode, String secretKey) {
        Map<String, Object> result;
        try {
            result = (Map<String, Object>) webClientBuilder.build()
                    .get()
                    .uri(baseUrl + "/accounts/resolve?account_number=" + accountNumber + "&account_bank=" + bankCode)
                    .header("Authorization", "Bearer " + secretKey)
                    .retrieve()
                    .onStatus(status -> status.isError(), resp ->
                            resp.bodyToMono(String.class).map(body -> {
                                log.warn("ng withdrawal resolve: status={} body={}", resp.statusCode(), truncate(body, 300));
                                return new FlutterwaveApiException(
                                        "Flutterwave resolve returned " + resp.statusCode() + ": " + body);
                            }))
                    .bodyToMono(Map.class)
                    .timeout(RESOLVE_TIMEOUT)
                    .block();
        } catch (FlutterwaveApiException e) {
            throw ApiException.badRequest("FLUTTERWAVE_ACCOUNT_UNRESOLVED",
                    "We could not confirm that bank account — check the bank and account number and try again.");
        } catch (Exception e) {
            log.warn("ng withdrawal resolve: Flutterwave unreachable account='****{}'",
                    accountNumber.substring(accountNumber.length() - 4), e);
            throw new ApiException("The bank service could not be reached — try again in a few minutes.",
                    HttpStatus.BAD_GATEWAY, "FLUTTERWAVE_UNREACHABLE");
        }

        if (result == null || !"success".equals(String.valueOf(result.get("status")))) {
            throw ApiException.badRequest("FLUTTERWAVE_ACCOUNT_UNRESOLVED",
                    "We could not confirm that bank account — check the bank and account number and try again.");
        }
        var data = (Map<String, Object>) result.get("data");
        if (data == null || data.get("account_name") == null || data.get("account_name").toString().isBlank()) {
            throw ApiException.badRequest("FLUTTERWAVE_ACCOUNT_UNRESOLVED",
                    "We could not confirm that bank account — check the bank and account number and try again.");
        }
        return data.get("account_name").toString();
    }

    /**
     * POST /v3/transfers — one attempt, no retry. A retry after a
     * timeout could double-send, so an unknown outcome is reported as
     * UNCERTAIN instead (the request-derived reference makes a later
     * deliberate retry safe — the provider answers a duplicate
     * reference with the original transfer).
     */
    @SuppressWarnings("unchecked")
    private TransferOutcome createTransfer(String secretKey, String bankCode, String accountNumber,
                                           BigDecimal amount, String reference) {
        var body = new HashMap<String, Object>();
        body.put("account_bank", bankCode);
        body.put("account_number", accountNumber);
        body.put("amount", amount);
        body.put("currency", "NGN");
        body.put("narration", "Wallet withdrawal");
        body.put("reference", reference);

        Map<String, Object> result;
        try {
            result = (Map<String, Object>) webClientBuilder.build()
                    .post()
                    .uri(baseUrl + "/transfers")
                    .header("Authorization", "Bearer " + secretKey)
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .onStatus(status -> status.isError(), resp ->
                            resp.bodyToMono(String.class).map(respBody -> {
                                log.warn("ng withdrawal transfer: status={} body={}", resp.statusCode(), truncate(respBody, 300));
                                return new FlutterwaveApiException(
                                        "Flutterwave transfers returned " + resp.statusCode() + ": " + respBody);
                            }))
                    .bodyToMono(Map.class)
                    .timeout(TRANSFER_TIMEOUT)
                    .block();
        } catch (FlutterwaveApiException e) {
            // Definitive provider decline — the error body carries the reason.
            return new TransferOutcome(OutcomeKind.DECLINED, null, providerDetail(e.getMessage()));
        } catch (Exception e) {
            // Timeout / connection drop — the transfer may or may not exist.
            log.warn("ng withdrawal transfer: uncertain outcome reference='{}'", reference, e);
            return new TransferOutcome(OutcomeKind.UNCERTAIN, null, e.getClass().getSimpleName());
        }

        if (result == null || "error".equals(String.valueOf(result.get("status")))) {
            return new TransferOutcome(OutcomeKind.DECLINED, null, providerDetail(result == null ? null : result.toString()));
        }
        var data = (Map<String, Object>) result.get("data");
        String transferId = data != null && data.get("id") != null ? String.valueOf(data.get("id")) : null;
        log.info("ng withdrawal transfer: accepted reference='{}' transferId='{}'", reference, transferId);
        return new TransferOutcome(OutcomeKind.ACCEPTED, transferId, null);
    }

    // ─── State transitions (each atomic — the HTTP calls happen outside them) ──

    /** Provider accepted the instruction: SETTLED with the transfer id, hold tx becomes WITHDRAW. */
    private WithdrawalDto settleAsSent(UUID requestId, String transferId, String reference) {
        return txTemplate.execute(status -> {
            var request = withdrawalRepo.findById(requestId)
                    .orElseThrow(() -> ApiException.notFound("Withdrawal request not found"));
            if (request.getStatus() != WithdrawalStatus.PENDING) {
                return WithdrawalDto.from(request);
            }
            request.setStatus(WithdrawalStatus.SETTLED);
            request.setSettledAt(Instant.now());
            request.setSuperAdminNote("Automated bank transfer accepted by provider — transfer id "
                    + transferId + ", reference " + reference + ".");
            withdrawalRepo.save(request);
            txRepo.findByProviderRef(requestId.toString()).ifPresent(holdTx -> {
                holdTx.setKind(TxKind.WITHDRAW);
                txRepo.save(holdTx);
            });
            return WithdrawalDto.from(request);
        });
    }

    /**
     * Provider declined before any money moved: the held amount goes back
     * to the wallet (WITHDRAW_RELEASE) and the request is FAILED. The
     * wallet restore happens FIRST so a crash mid-transition can only
     * leave a PENDING request with the money already back — never a
     * FAILED request with the money still held.
     */
    private void releaseAndFail(UUID requestId, String note) {
        txTemplate.executeWithoutResult(status -> {
            var request = withdrawalRepo.findById(requestId)
                    .orElseThrow(() -> ApiException.notFound("Withdrawal request not found"));
            if (request.getStatus() != WithdrawalStatus.PENDING) {
                return;
            }
            var walletEntity = walletRepo.findByUserId(request.getUser().getId())
                    .orElseThrow(() -> ApiException.notFound("Wallet not found"));
            var wallet = em.find(Wallet.class, walletEntity.getId(), LockModeType.PESSIMISTIC_WRITE);
            BigDecimal newBalance = wallet.getBalance().add(request.getAmount(), MathContext.DECIMAL64);
            wallet.setBalance(newBalance);
            walletRepo.save(wallet);
            txRepo.save(Transaction.builder()
                    .walletId(wallet.getId())
                    .kind(TxKind.WITHDRAW_RELEASE)
                    .amount(request.getAmount())
                    .balanceAfter(newBalance)
                    .providerRef(requestId.toString())
                    .metadata(Map.of("withdrawalRequestId", requestId.toString()))
                    .build());
            request.setStatus(WithdrawalStatus.FAILED);
            request.setAdminNote(note);
            request.setReviewedAt(Instant.now());
            withdrawalRepo.save(request);
        });
    }

    /** Dispatch outcome unknown: hold stays, request stays PENDING with the reference named for the admin. */
    private void markUncertain(UUID requestId, String reference) {
        txTemplate.executeWithoutResult(status -> {
            var request = withdrawalRepo.findById(requestId)
                    .orElseThrow(() -> ApiException.notFound("Withdrawal request not found"));
            if (request.getStatus() != WithdrawalStatus.PENDING) {
                return;
            }
            request.setAdminNote("Transfer dispatch uncertain — verify reference " + reference
                    + " in the Flutterwave dashboard before retrying. Do not re-send with a new reference.");
            withdrawalRepo.save(request);
        });
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    /** The provider's own error message from a JSON error body, truncated; the raw text when none is readable. */
    private static String providerDetail(String text) {
        if (text == null || text.isBlank()) return "the provider declined the transfer";
        String trimmed = text.trim();
        int msgIdx = trimmed.indexOf("\"message\"");
        if (msgIdx < 0) return truncate(trimmed, 200);
        int colon = trimmed.indexOf(':', msgIdx);
        int openQuote = colon < 0 ? -1 : trimmed.indexOf('"', colon);
        int closeQuote = openQuote < 0 ? -1 : trimmed.indexOf('"', openQuote + 1);
        if (openQuote < 0 || closeQuote < 0) return truncate(trimmed, 200);
        String msg = trimmed.substring(openQuote + 1, closeQuote);
        return msg.isBlank() ? truncate(trimmed, 200) : msg;
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
