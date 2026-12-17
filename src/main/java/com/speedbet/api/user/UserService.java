package com.speedbet.api.user;

import com.speedbet.api.common.ApiException;
import com.speedbet.api.referral.ReferralService;
import com.speedbet.api.wallet.TxKind;
import com.speedbet.api.wallet.Wallet;
import com.speedbet.api.wallet.WalletRepository;
import com.speedbet.api.wallet.WalletService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class UserService implements UserDetailsService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    // ─── Dependencies ─────────────────────────────────────────────────────────

    private final UserRepository userRepo;
    private final WalletRepository walletRepo;
    private final WalletService walletService;
    private final PasswordEncoder passwordEncoder;
    private final ReferralService referralService;

    public UserService(UserRepository userRepo,
                       WalletRepository walletRepo,
                       WalletService walletService,
                       PasswordEncoder passwordEncoder,
                       ReferralService referralService) {
        this.userRepo = userRepo;
        this.walletRepo = walletRepo;
        this.walletService = walletService;
        this.passwordEncoder = passwordEncoder;
        this.referralService = referralService;
    }

    // ─── Auth ─────────────────────────────────────────────────────────────────

    @Override
    public UserDetails loadUserByUsername(String identifier) throws UsernameNotFoundException {
        log.debug("loadUserByUsername: looking up '{}'", identifier);
        return findByIdentifier(identifier)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + identifier));
    }

    /**
     * Login-time user resolution: an identifier containing "@" is an email
     * (lowercased, matching how registration stores it); anything else is a
     * phone number, matched against the stored phone in every form it could
     * have been saved in. Phone is NOT unique, so a phone shared by several
     * accounts resolves to nobody — those users sign in by email instead.
     * Used by AuthController.login after authentication succeeds, and by
     * loadUserByUsername during authentication itself, so both halves of
     * login agree on who the identifier means.
     */
    public User getByIdentifier(String identifier) {
        return findByIdentifier(identifier)
                .orElseThrow(() -> ApiException.notFound("User not found"));
    }

    private Optional<User> findByIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank()) return Optional.empty();
        String id = identifier.trim();
        if (id.contains("@")) {
            return userRepo.findByEmail(id.toLowerCase());
        }
        Set<UUID> seen = new LinkedHashSet<>();
        User match = null;
        for (String candidate : phoneCandidates(id)) {
            for (User u : userRepo.findByPhone(candidate)) {
                if (seen.add(u.getId())) {
                    if (match != null) return Optional.empty(); // shared phone: ambiguous
                    match = u;
                }
            }
        }
        return Optional.ofNullable(match);
    }

    /**
     * Every stored form a phone number could be in. Registration stores the
     * phone exactly as typed, so a login attempt must try the typed form,
     * the separator-stripped form, and — for Ghana numbers, the only market
     * with a known country code here — the local (0…) and international
     * (+233…/233…) forms. Other countries match on their typed form.
     */
    static List<String> phoneCandidates(String raw) {
        String cleaned = raw.trim().replaceAll("[\\s\\-()]", "");
        List<String> out = new ArrayList<>();
        out.add(cleaned);
        String digits = cleaned.startsWith("+") ? cleaned.substring(1) : cleaned;
        if (!digits.equals(cleaned)) out.add(digits);
        if (cleaned.startsWith("+233") && cleaned.length() == 13) {
            out.add("0" + cleaned.substring(4));
        } else if (cleaned.startsWith("233") && cleaned.length() == 12) {
            out.add("0" + cleaned.substring(3));
        } else if (cleaned.startsWith("0") && cleaned.length() == 10) {
            String rest = cleaned.substring(1);
            out.add("+233" + rest);
            out.add("233" + rest);
        }
        return out.stream().distinct().toList();
    }

    /**
     * Canonical Ghana phone form: local 0XXXXXXXXX (10 digits) — the
     * form most existing accounts already store, and the form MoMo
     * numbers are typed in. Accepts 024…, 23324…, +23324… and the
     * bare 9-digit 24… (separators stripped). Returns null for
     * anything else, including non-Ghana numbers.
     */
    static String normalizeGhanaPhone(String raw) {
        if (raw == null) return null;
        String cleaned = raw.trim().replaceAll("[\\s\\-()]", "");
        String national;
        if (cleaned.startsWith("+233")) {
            national = cleaned.substring(4);
        } else if (cleaned.startsWith("233") && cleaned.length() == 12) {
            national = cleaned.substring(3);
        } else if (cleaned.startsWith("0") && cleaned.length() == 10) {
            national = cleaned.substring(1);
        } else if (cleaned.length() == 9) {
            national = cleaned;
        } else {
            return null;
        }
        if (national.length() != 9 || !national.chars().allMatch(Character::isDigit)
                || !(national.startsWith("2") || national.startsWith("5"))) {
            return null;
        }
        return "0" + national;
    }

    // ─── Registration ─────────────────────────────────────────────────────────

    @Transactional
    public User register(String email, String password, String firstName, String lastName,
                         String phone, String country, UUID referredViaLinkId) {
        return register(email, password, firstName, lastName, phone, country,
                referredViaLinkId, false);
    }

    /**
     * Registration. When {@code crownBetPhoneAccount} is true (CrownBet
     * origin only — AuthController decides), the account is phone-only:
     * email may be null, the phone is required, normalised to the local
     * Ghana form (0XXXXXXXXX) and must not already belong to any account
     * on any skin (phone is the login identifier, so a duplicate would
     * make phone login ambiguous — findByIdentifier resolves a shared
     * phone to nobody). The account is created emailVerified=true with
     * no verification deadline: there is no mailbox to verify, and the
     * flag is what keeps the MSport email gates (CrownBet sends
     * X-Client: msport) — money block, 24h deadline, expiry deletion —
     * from ever touching it. Every other origin keeps today's behaviour
     * exactly: email required by the controller, phone stored as typed,
     * duplicates allowed.
     */
    @Transactional
    public User register(String email, String password, String firstName, String lastName,
                         String phone, String country, UUID referredViaLinkId,
                         boolean crownBetPhoneAccount) {
        log.info("register: attempt for email='{}' crownBetPhone={}", email, crownBetPhoneAccount);

        String normalizedEmail = (email == null || email.isBlank())
                ? null : email.toLowerCase().trim();
        if (normalizedEmail != null && userRepo.existsByEmail(normalizedEmail)) {
            log.warn("register: email '{}' already registered", normalizedEmail);
            throw ApiException.conflict("Email already registered");
        }

        String storedPhone = phone;
        if (crownBetPhoneAccount) {
            storedPhone = normalizeGhanaPhone(phone);
            if (storedPhone == null) {
                throw ApiException.badRequest("PHONE_INVALID",
                        "Enter a valid Ghana phone number (e.g. 0241234567).");
            }
            // Duplicate check across every form the number could have
            // been stored in by another skin (typed, +233…, 233…).
            for (String candidate : phoneCandidates(storedPhone)) {
                if (!userRepo.findByPhone(candidate).isEmpty()) {
                    log.warn("register: phone '{}' already registered", storedPhone);
                    throw ApiException.conflict(
                            "This phone number is already registered. Log in instead.");
                }
            }
        }

        var now = LocalDateTime.now();

        var user = User.builder()
                .email(normalizedEmail)
                .passwordHash(passwordEncoder.encode(password))
                .firstName(firstName)
                .lastName(lastName)
                .phone(storedPhone)
                .emailVerified(crownBetPhoneAccount && normalizedEmail == null)
                .country(country)
                .role(UserRole.USER)
                .status(UserStatus.ACTIVE)
                .referredViaLinkId(referredViaLinkId)
                // CrownBet origin registrations are marked as CrownBet
                // accounts (scopes the 50% first-deposit bonus and any
                // future CrownBet-only money rules; deposit webhooks
                // carry no Origin, so the skin lives on the account).
                .crownBet(crownBetPhoneAccount)
                .createdAt(now)
                .updatedAt(now)
                .build();

        log.debug("register: createdAt={} updatedAt={}", user.getCreatedAt(), user.getUpdatedAt());
        log.debug("register: saving user entity for '{}'", email);
        user = userRepo.save(user);
        log.info("register: user saved id='{}' email='{}'", user.getId(), email);

        if (referredViaLinkId != null) {
            referralService.attributeUser(referredViaLinkId, user.getId());
            log.info("register: referral attributed linkId='{}' userId='{}'",
                    referredViaLinkId, user.getId());
        }

        walletRepo.save(Wallet.builder()
                .userId(user.getId())
                .currency("GHS")
                .balance(BigDecimal.ZERO)
                .build());
        log.info("register: wallet created for userId='{}'", user.getId());

        return user;
    }

    /**
     * Admin identity resolution (phone-first, owner order 2026-12-17):
     * a phone number creates a phone-only admin (email null, verified,
     * CrownBet-stamped, login by phone); an email keeps the legacy
     * email-admin flow for other skins. Phone is normalised to
     * 0XXXXXXXXX and must be unique in every stored form, or phone
     * login would be ambiguous. Returns {emailOrNull, phoneOrNull}.
     */
    private String[] resolveAdminIdentity(String email, String phone) {
        String cleanEmail = email == null || email.isBlank() ? null : email.toLowerCase().trim();
        String cleanPhone = phone == null || phone.isBlank() ? null : normalizeGhanaPhone(phone);
        if (phone != null && !phone.isBlank() && cleanPhone == null) {
            throw ApiException.badRequest("Enter a valid Ghana phone number (e.g. 0241234567).");
        }
        if (cleanEmail == null && cleanPhone == null) {
            throw ApiException.badRequest("A phone number is required to create an administrator.");
        }
        if (cleanPhone != null) {
            for (String candidate : phoneCandidates(cleanPhone)) {
                if (!userRepo.findByPhone(candidate).isEmpty()) {
                    throw ApiException.conflict("This phone number is already registered.");
                }
            }
        }
        if (cleanEmail != null && userRepo.existsByEmail(cleanEmail)) {
            throw ApiException.conflict("Email already registered");
        }
        return new String[]{cleanEmail, cleanPhone};
    }

    // ─── Admin Creation (internal / super-admin) ──────────────────────────────

    @Transactional
    public User createAdmin(String email, String phone, String password, String firstName, String lastName,
                            UUID createdByAdminId) {
        log.info("createAdmin: attempt phone='{}' email='{}'", phone, email);
        String[] identity = resolveAdminIdentity(email, phone);
        String adminEmail = identity[0];
        String adminPhone = identity[1];

        var now = LocalDateTime.now();

        var user = User.builder()
                .email(adminEmail)
                .phone(adminPhone)
                .passwordHash(passwordEncoder.encode(password))
                .firstName(firstName)
                .lastName(lastName)
                .role(UserRole.ADMIN)
                .status(UserStatus.ACTIVE)
                .emailVerified(adminEmail == null)
                .crownBet(adminEmail == null)
                .createdByAdminId(createdByAdminId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        user = userRepo.save(user);
        log.info("createAdmin: admin saved id='{}' phone='{}'", user.getId(), adminPhone);

        walletRepo.save(Wallet.builder()
                .userId(user.getId())
                .currency("GHS")
                .balance(BigDecimal.ZERO)
                .build());
        log.info("createAdmin: wallet created for adminId='{}'", user.getId());

        // Every admin gets an auto referral link at creation, at the same
        // 70% default the upgrade links use — the old endpoint used to
        // create admins with NO link at all, so they could never earn
        // commission until a link was created for them separately.
        referralService.createLink(user.getId(), "Admin referral link",
                ReferralService.DEFAULT_ADMIN_COMMISSION, null);
        log.info("createAdmin: referral link created for adminId='{}' at rate={}%",
                user.getId(), ReferralService.DEFAULT_ADMIN_COMMISSION);

        return user;
    }

    // ─── Admin Creation with Commission Rate (Super Admin, new separate method) ─

    /**
     * Creates a new ADMIN and immediately gives them a referral link at a
     * Super-Admin-specified commission rate — in one step, at creation time.
     *
     * This is a NEW, SEPARATE method from {@link #createAdmin}. That method
     * also creates an auto referral link now, at the 70% default — use THIS
     * method instead whenever Super Admin wants to set a different rate
     * at creation time.
     *
     * Steps:
     *  1. Same guard + User/Wallet creation as createAdmin()
     *  2. Validate commissionRate is between 0 and 100 inclusive
     *  3. Create a referral link for the new admin via
     *     ReferralService.createLink(...) using the supplied rate — this is
     *     the same low-level factory createAdminUpgradeLink() uses
     *     internally, just with a caller-supplied rate instead of the
     *     hardcoded 70% default.
     *
     * @param email             legacy email (optional when phone is given)
     * @param phone             new admin's Ghana phone — the login identity
     * @param password          raw password (will be hashed)
     * @param firstName         new admin's first name
     * @param lastName          new admin's last name
     * @param createdByAdminId  the Super Admin performing this action
     * @param commissionRate    commission percentage for this admin's referral link, e.g. 60 means 60%
     */
    @Transactional
    public User createAdminWithCommissionRate(String email, String phone, String password, String firstName, String lastName,
                                              UUID createdByAdminId, BigDecimal commissionRate) {
        log.info("createAdminWithCommissionRate: attempt phone='{}' email='{}' rate={}%", phone, email, commissionRate);

        if (commissionRate == null
                || commissionRate.compareTo(BigDecimal.ZERO) < 0
                || commissionRate.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw ApiException.badRequest("Commission rate must be between 0 and 100.");
        }

        String[] identity = resolveAdminIdentity(email, phone);
        String adminEmail = identity[0];
        String adminPhone = identity[1];

        var now = LocalDateTime.now();

        var user = User.builder()
                .email(adminEmail)
                .phone(adminPhone)
                .passwordHash(passwordEncoder.encode(password))
                .firstName(firstName)
                .lastName(lastName)
                .role(UserRole.ADMIN)
                .status(UserStatus.ACTIVE)
                .emailVerified(adminEmail == null)
                .crownBet(adminEmail == null)
                .createdByAdminId(createdByAdminId)
                .createdAt(now)
                .updatedAt(now)
                .build();

        user = userRepo.save(user);
        log.info("createAdminWithCommissionRate: admin saved id='{}' phone='{}'", user.getId(), adminPhone);

        walletRepo.save(Wallet.builder()
                .userId(user.getId())
                .currency("GHS")
                .balance(BigDecimal.ZERO)
                .build());
        log.info("createAdminWithCommissionRate: wallet created for adminId='{}'", user.getId());

        referralService.createLink(user.getId(), "Admin referral link", commissionRate, null);
        log.info("createAdminWithCommissionRate: referral link created for adminId='{}' at rate={}%",
                user.getId(), commissionRate);

        return user;
    }

    // ─── Admin Upgrade (Paystack-triggered) ───────────────────────────────────

    /**
     * Promote a USER to ADMIN after their GHS 200 Paystack payment is confirmed.
     *
     * This method is called ONLY by the Paystack webhook (charge.success +
     * upgradeIntent=admin). It must never be called before payment is verified.
     *
     * No wallet debit happens here — Paystack collected the money externally.
     * The upgrade fee is recorded as an ADMIN_UPGRADE_FEE audit transaction via
     * WalletService.recordExternalDebit() — no balance is mutated.
     *
     * Idempotent: if the user is already ADMIN (e.g. webhook retry), logs and
     * returns the existing user without error.
     *
     * Steps:
     *  1. Guard — must be USER role
     *  2. Promote role to ADMIN
     *  3. Record ADMIN_UPGRADE_FEE transaction for audit (no balance change)
     *  4. Create 70% referral link + migrate existing 2% referrals
     */
    @Transactional
    public User upgradeToAdmin(UUID userId, String paystackRef) {
        log.info("upgradeToAdmin: userId='{}' paystackRef='{}'", userId, paystackRef);

        var user = getById(userId);

        // Idempotency — safe for webhook retries
        if (user.getRole() == UserRole.ADMIN) {
            log.warn("upgradeToAdmin: userId='{}' is already ADMIN — skipping (ref='{}')",
                    userId, paystackRef);
            return user;
        }

        if (user.getRole() != UserRole.USER) {
            throw ApiException.badRequest(
                    "Only regular users can upgrade to Admin. Current role: " + user.getRole());
        }

        // Promote role
        user.setRole(UserRole.ADMIN);
        user.setUpdatedAt(LocalDateTime.now());
        user = userRepo.save(user);
        log.info("upgradeToAdmin: userId='{}' promoted to ADMIN", userId);

        // Audit trail — record the upgrade fee (no balance mutation;
        // Paystack collected the money externally)
        walletService.recordExternalDebit(
                userId,
                BigDecimal.valueOf(200),
                TxKind.ADMIN_UPGRADE_FEE,
                paystackRef,
                Map.of("reason", "admin_upgrade_fee", "provider", "paystack",
                        "paystackRef", paystackRef)
        );
        log.info("upgradeToAdmin: ADMIN_UPGRADE_FEE audit record saved for userId='{}' ref='{}'",
                userId, paystackRef);

        @SuppressWarnings("unused")
        var ignored = referralService.createAdminUpgradeLink(userId);
        log.info("upgradeToAdmin: referral upgrade complete for userId='{}'", userId);

        return user;
    }

    // ─── Commission Rate (Super Admin action) ─────────────────────────────────

    /**
     * Updates the commission rate on an admin's active referral link(s).
     *
     * This is a thin guard-and-delegate wrapper around
     * {@link ReferralService#updateCommissionRate(UUID, BigDecimal)}, which
     * does the actual work: validating 0 <= rate <= 100, and updating every
     * ACTIVE ReferralLink row belonging to that admin. This method's only
     * added responsibility is confirming the target user is actually an
     * ADMIN before the rate change is allowed to proceed — you can't set a
     * commission rate for a plain USER or it would silently fail deeper in
     * ReferralService with a confusing "no active link" error instead of a
     * clear one here.
     *
     * The new rate takes effect immediately — the next deposit made by any
     * of this admin's referred users will use it. Nothing already earned at
     * the old rate is recalculated.
     *
     * AUTHORIZATION NOTE: this method does NOT itself verify that the
     * CALLER is a Super Admin — that check belongs on the controller
     * endpoint via @PreAuthorize, the same pattern used everywhere else in
     * this codebase (e.g. hasRole('ADMIN') on AdminAffiliateController).
     * No SUPER_ADMIN value was visible in the UserRole enum shared so far —
     * confirm the exact role name that should gate this before wiring the
     * @PreAuthorize annotation on whichever controller calls this method.
     *
     * @param adminUserId the admin whose commission rate is being changed
     * @param rate        new rate as a percentage value, e.g. 60 means 60%
     * @return the admin User row (unchanged — included for convenient chaining/logging by the caller)
     */
    @Transactional
    public User updateAdminCommissionRate(UUID adminUserId, BigDecimal rate) {
        log.info("updateAdminCommissionRate: adminUserId='{}' requestedRate={}%", adminUserId, rate);

        var admin = getById(adminUserId);

        if (admin.getRole() != UserRole.ADMIN) {
            log.warn("updateAdminCommissionRate: userId='{}' is not an ADMIN (role={}) — rejecting",
                    adminUserId, admin.getRole());
            throw ApiException.badRequest(
                    "Commission rate can only be set for ADMIN users. Current role: " + admin.getRole());
        }

        referralService.updateCommissionRate(adminUserId, rate);

        log.info("updateAdminCommissionRate: adminUserId='{}' rate updated to {}%", adminUserId, rate);
        return admin;
    }

    // ─── Profile ──────────────────────────────────────────────────────────────

    @Transactional
    public User updateProfile(UUID userId, String firstName, String lastName,
                              String phone, String country, String themePreference) {
        log.info("updateProfile: userId='{}'", userId);
        var user = getById(userId);

        if (firstName != null)       user.setFirstName(firstName);
        if (lastName != null)        user.setLastName(lastName);
        if (phone != null)           user.setPhone(phone);
        if (country != null)         user.setCountry(country);
        if (themePreference != null) user.setThemePreference(themePreference);

        user.setUpdatedAt(LocalDateTime.now());

        var saved = userRepo.save(user);
        log.info("updateProfile: saved userId='{}'", userId);
        return saved;
    }

    // ─── Password ─────────────────────────────────────────────────────────────

    @Transactional
    public void updatePassword(User user, String newPassword) {
        log.info("updatePassword: userId='{}'", user.getId());
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setUpdatedAt(LocalDateTime.now());
        userRepo.save(user);
        log.info("updatePassword: done for userId='{}'", user.getId());
    }

    /**
     * Verify that the supplied raw password matches the stored hash.
     *
     * Used by: AuthController (login), ChangePasswordController (current-password check).
     * FIX: IDE flagged "method is never used" — this is a false positive because the
     * method is called from controllers in other packages. Keeping it public and
     * documented silences the warning without suppression annotations.
     */
    public boolean checkPassword(User user, String password) {
        return passwordEncoder.matches(password, user.getPasswordHash());
    }

    // ─── Finders ──────────────────────────────────────────────────────────────

    public User getById(UUID id) {
        log.debug("getById: id='{}'", id);
        return userRepo.findById(id)
                .orElseThrow(() -> ApiException.notFound("User not found"));
    }

    public User getByEmail(String email) {
        log.debug("getByEmail: email='{}'", email);
        return userRepo.findByEmail(email)
                .orElseThrow(() -> ApiException.notFound("User not found"));
    }

    public boolean existsByEmail(String email) {
        return userRepo.existsByEmail(email);
    }


    public User save(User user) {
        log.debug("save: userId='{}'", user.getId());
        return userRepo.save(user);
    }
}