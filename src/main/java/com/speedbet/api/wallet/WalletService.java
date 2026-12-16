package com.speedbet.api.wallet;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.user.User;
import com.speedbet.api.user.UserRole;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    /** CrownBet first-deposit bonus: 50% of a first deposit strictly above GH₵200. */
    private static final BigDecimal CROWN_BET_BONUS_THRESHOLD = new BigDecimal("200");
    private static final BigDecimal CROWN_BET_BONUS_RATE = new BigDecimal("0.5");

    private final WalletRepository walletRepo;
    private final TransactionRepository txRepo;
    private final EntityManager em;

    public Wallet getWallet(UUID userId) {
        return walletRepo.findByUserId(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));
    }

    // ── ADDED ────────────────────────────────────────────────────────
    // Everything below this line is new. Nothing above it was touched.

    /** Convenience read — same lookup as getWallet(), just returns the balance directly. */
    public BigDecimal getBalance(UUID userId) {
        return getWallet(userId).getBalance();
    }

    /**
     * Lean debit for callers that don't have a provider reference or extra
     * metadata to attach (e.g. an in-game stake). Delegates to the full
     * debit() below, so it gets the same SERIALIZABLE isolation, pessimistic
     * row lock, and insufficient-balance check — this is not a separate
     * code path, just a shorter call for the common case.
     */
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction debit(UUID userId, BigDecimal amount, TxKind kind) {
        return debit(userId, amount, kind, null, Map.of());
    }

    /** Lean credit counterpart — e.g. a game payout with no external provider ref. */
    @Transactional
    public Transaction credit(UUID userId, BigDecimal amount, TxKind kind) {
        return credit(userId, amount, kind, null, Map.of());
    }

    // ── END ADDED ────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction debit(UUID userId, BigDecimal amount, TxKind kind,
                             String providerRef, Map<String, Object> metadata) {
        var wallet = em.find(Wallet.class,
                walletRepo.findByUserId(userId).orElseThrow().getId(),
                LockModeType.PESSIMISTIC_WRITE);

        if (wallet.getBalance().compareTo(amount) < 0)
            throw ApiException.unprocessable("Insufficient balance");

        wallet.setBalance(wallet.getBalance().subtract(amount, MathContext.DECIMAL64));

        return txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount.negate())
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());
    }

    /** True when a transaction with this provider reference has already been recorded. */
    public boolean alreadyProcessed(String providerRef) {
        return providerRef != null && txRepo.existsByProviderRef(providerRef);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Transaction credit(UUID userId, BigDecimal amount, TxKind kind,
                              String providerRef, Map<String, Object> metadata) {
        // Lock the wallet row FIRST (same pattern as debit): concurrent credits
        // for this wallet serialise here, so the provider-ref check below can
        // no longer be raced. Before this, two duplicate webhook deliveries a
        // few ms apart both passed existsByProviderRef under a plain
        // transaction, wrote duplicate DEPOSIT rows, and BOTH triggered
        // referral commission — a double credit + double commission.
        var wallet = em.find(Wallet.class,
                walletRepo.findByUserId(userId)
                        .orElseThrow(() -> ApiException.notFound("Wallet not found")).getId(),
                LockModeType.PESSIMISTIC_WRITE);

        // Idempotency check — race-free under the wallet lock + SERIALIZABLE.
        if (providerRef != null && txRepo.existsByProviderRef(providerRef))
            throw ApiException.conflict("Transaction already processed: " + providerRef);

        // CrownBet 50% first-deposit bonus — decided BEFORE the deposit
        // row is written, inside this same transaction and under the
        // wallet row lock above, so duplicate webhook deliveries cannot
        // double-award: the retry 409s on the provider ref before it
        // ever reaches here, and concurrent credits serialise on the lock.
        boolean crownBetBonus = kind == TxKind.DEPOSIT
                && isCrownBetFirstDepositBonus(userId, wallet, amount, metadata);

        wallet.setBalance(wallet.getBalance().add(amount, MathContext.DECIMAL64));
        walletRepo.save(wallet);

        Transaction depositTx = txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount)
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());

        if (crownBetBonus) {
            BigDecimal bonus = amount.multiply(CROWN_BET_BONUS_RATE)
                    .setScale(2, RoundingMode.HALF_UP);
            // Own ledger row (WELCOME_BONUS), own idempotency ref tied to
            // the deposit's ref, credited straight to the wallet balance.
            // No cap, no wagering/rollover — the bonus is plain balance.
            String bonusRef = "crownbet-first-deposit-bonus:"
                    + (providerRef != null ? providerRef : depositTx.getId());
            wallet.setBalance(wallet.getBalance().add(bonus, MathContext.DECIMAL64));
            walletRepo.save(wallet);
            txRepo.save(Transaction.builder()
                    .walletId(wallet.getId())
                    .kind(TxKind.WELCOME_BONUS)
                    .amount(bonus)
                    .balanceAfter(wallet.getBalance())
                    .providerRef(bonusRef)
                    .metadata(Map.of(
                            "source", "CROWN_BET_FIRST_DEPOSIT_BONUS",
                            "depositAmount", amount.toPlainString(),
                            "bonusRate", "50%",
                            "depositReference", providerRef == null ? "" : providerRef))
                    .build());
            log.info("crownBet first-deposit bonus: userId='{}' deposit={} bonus={} newBalance={}",
                    userId, amount, bonus, wallet.getBalance());
        }

        return depositTx;
    }

    /**
     * CrownBet 50% first-deposit bonus eligibility, checked at confirmed
     * credit time (gateway webhook / verified callback / manual-deposit
     * approval all land in credit() above — never at initiation).
     *
     * All of these must hold:
     *  - amount strictly above GH₵200 (exactly 200 does not qualify);
     *  - a Ghana-cedi deposit: metadata currency, when a gateway stamps
     *    one, must be GHS; NG-market rows (market=ng, ngnAmountSent) and
     *    super-admin add-funds (source=SUPER_ADMIN — not the user
     *    depositing) never qualify;
     *  - a CrownBet account: users.crown_bet is stamped at CrownBet
     *    registration and on CrownBet login/refresh, and phone-only
     *    accounts (email == null) can only be created from the CrownBet
     *    origin, so they are CrownBet by construction. Deposit webhooks
     *    carry no Origin, so this account marker is the scope — users of
     *    every other skin are untouched. Staff roles never qualify;
     *  - the user's first deposit ever (no prior user DEPOSIT row;
     *    super-admin add-funds rows do not consume it) and no prior
     *    WELCOME_BONUS — once per user, ever.
     */
    private boolean isCrownBetFirstDepositBonus(UUID userId, Wallet wallet,
                                                BigDecimal amount,
                                                Map<String, Object> metadata) {
        if (amount == null || amount.compareTo(CROWN_BET_BONUS_THRESHOLD) <= 0) return false;
        if (wallet.getCurrency() != null && !"GHS".equalsIgnoreCase(wallet.getCurrency())) return false;
        if (metadata != null) {
            if ("SUPER_ADMIN".equals(String.valueOf(metadata.get("source")))) return false;
            Object currency = metadata.get("currency");
            if (currency != null && !"GHS".equalsIgnoreCase(String.valueOf(currency).trim())) return false;
            if ("ng".equalsIgnoreCase(String.valueOf(metadata.get("market")))) return false;
            if (metadata.containsKey("ngnAmountSent")) return false;
        }
        User user = em.find(User.class, userId);
        if (user == null || user.getRole() != UserRole.USER) return false;
        if (!user.isCrownBet() && user.getEmail() != null) return false;
        if (txRepo.existsByWalletIdAndKind(wallet.getId(), TxKind.WELCOME_BONUS)) return false;
        return txRepo.countUserDepositsByWalletId(wallet.getId()) == 0;
    }

    /**
     * Record an audit-only transaction for money collected externally by Paystack.
     *
     * The wallet balance is NOT mutated — Paystack took the funds directly.
     * This exists purely so the transaction log has a row that reconciles against
     * the Paystack dashboard (e.g. the GHS 200 admin upgrade fee).
     *
     * Idempotent: if providerRef already exists in the transaction table the
     * existing row is returned silently — safe for webhook retries.
     *
     * amount is stored as a negative value (matching the debit convention) so
     * reporting queries that sum amounts produce correct totals.
     */
    @Transactional
    public Transaction recordExternalDebit(UUID userId, BigDecimal amount, TxKind kind,
                                           String providerRef, Map<String, Object> metadata) {
        // Idempotency — same guard pattern as credit()
        if (providerRef != null && txRepo.existsByProviderRef(providerRef)) {
            return txRepo.findByProviderRef(providerRef)
                    .orElseThrow(() -> ApiException.internal("Idempotency read failed for ref: " + providerRef));
        }

        var wallet = walletRepo.findByUserId(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));

        // No balance mutation — external provider already collected the funds.
        // balanceAfter reflects the current balance unchanged so the audit row
        // is accurate at the time of recording.
        return txRepo.save(Transaction.builder()
                .walletId(wallet.getId())
                .kind(kind)
                .amount(amount.negate())      // negative = money left the user, matches debit convention
                .balanceAfter(wallet.getBalance())
                .providerRef(providerRef)
                .metadata(metadata)
                .build());
    }

    public Page<Transaction> getTransactions(UUID userId, Pageable pageable) {
        var wallet = getWallet(userId);
        return txRepo.findByWalletIdOrderByCreatedAtDesc(wallet.getId(), pageable);
    }
}