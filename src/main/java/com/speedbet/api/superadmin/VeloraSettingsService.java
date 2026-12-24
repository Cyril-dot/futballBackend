package com.speedbet.api.superadmin;

import com.speedbet.api.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * Reads and writes the Velora settings singleton (CrownBet Ghana MoMo
 * hosted OTP checkout). Stored value wins, env is the fallback
 * (POTPAY_SECRET_KEY / VELORA_APPROVED_DOMAIN); the secret is
 * AES-256-GCM encrypted at rest and only ever returned masked. The rail
 * ships OFF and is turned on from the panel once the secret and the
 * Velora-approved domain are saved.
 *
 * Hot-path accessors never throw: a resolution failure (missing table,
 * undecryptable secret) reads as "not configured / disabled" so a deposit
 * or webhook fails closed instead of 500ing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VeloraSettingsService {

    public static final String DEFAULT_BASE_URL = "https://elsemat.marketpaygh.online/api";
    /** Callback Velora POSTs to (and redirects the browser to) — the live CrownBet backend. */
    public static final String DEFAULT_CALLBACK_URL =
            "https://futballbackend-1.onrender.com/api/webhooks/velora";

    private static final Duration TEST_CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final VeloraSettingsRepository settings;

    @Value("${POTPAY_SECRET_KEY:}")
    private String envSecretKey;

    @Value("${VELORA_APPROVED_DOMAIN:}")
    private String envApprovedDomain;

    @Value("${VELORA_BASE_URL:}")
    private String envBaseUrl;

    @Value("${VELORA_CALLBACK_URL:}")
    private String envCallbackUrl;

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    /** The callback URL sent on initialize; VELORA_CALLBACK_URL overrides the live default. */
    public String callbackUrl() {
        String url = envCallbackUrl == null ? "" : envCallbackUrl.trim();
        return url.isBlank() ? DEFAULT_CALLBACK_URL : url;
    }

    /** One resolved snapshot. The secret is plaintext here — never serialise this. */
    public record Resolved(
            boolean enabled,
            String baseUrl,
            String secretKey,
            String approvedDomain,
            String callbackUrl,
            Instant updatedAt,
            String updatedBy) {
    }

    /** Resolve every field once (single row read): stored value wins, env is the fallback. */
    @Transactional(readOnly = true)
    public Resolved resolved() {
        VeloraSettings row = settings.findById(VeloraSettings.SINGLETON_ID).orElse(null);

        String storedSecret = null;
        if (row != null && row.getSecretKeyEncrypted() != null && !row.getSecretKeyEncrypted().isBlank()) {
            storedSecret = VeloraSettingsCrypto.decrypt(jwtSecret, row.getSecretKeyEncrypted());
        }
        String secretKey = normaliseSecret(
                (storedSecret != null && !storedSecret.isBlank()) ? storedSecret : envSecretKey);

        String approvedDomain = row != null && row.getApprovedDomain() != null
                && !row.getApprovedDomain().isBlank()
                ? normaliseDomain(row.getApprovedDomain())
                : normaliseDomain(envApprovedDomain);

        boolean enabled = row != null && row.getEnabled() != null && row.getEnabled();

        String baseUrl = row != null && row.getBaseUrl() != null && !row.getBaseUrl().isBlank()
                ? row.getBaseUrl().trim()
                : (envBaseUrl == null || envBaseUrl.isBlank() ? DEFAULT_BASE_URL : envBaseUrl.trim());
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        return new Resolved(enabled, baseUrl, secretKey, approvedDomain, callbackUrl(),
                row == null ? null : row.getUpdatedAt(),
                row == null ? null : row.getUpdatedBy());
    }

    /** Resolved config, or null when resolution itself fails. NEVER throws. */
    public Resolved resolvedOrNull() {
        try {
            return resolved();
        } catch (Exception e) {
            log.warn("velora settings: unreadable — treating as not configured: {}", e.getMessage());
            return null;
        }
    }

    /** Masked view for the panel — the full secret is never returned. */
    @Transactional(readOnly = true)
    public VeloraSettingsDtos.SettingsResponse maskedView() {
        Resolved r = resolved();
        return new VeloraSettingsDtos.SettingsResponse(
                r.enabled(),
                r.baseUrl(),
                r.approvedDomain(),
                VeloraSettingsCrypto.mask(r.secretKey()),
                r.secretKey() != null && !r.secretKey().isBlank(),
                r.callbackUrl());
    }

    /**
     * Partial update: only supplied fields change, so the secret, the
     * approved domain, the enabled switch and the base URL each save
     * independently. A blank/absent secret or domain keeps the stored
     * one — there is no way to clear them from this endpoint.
     */
    @Transactional
    public VeloraSettingsDtos.SettingsResponse update(
            VeloraSettingsDtos.UpdateSettingsRequest req, String updatedBy) {
        if (req == null) throw ApiException.badRequest("Nothing to save.");

        boolean savingSecret = req.secretKey() != null && !req.secretKey().isBlank();
        if (savingSecret && req.secretKey().contains("•")) {
            // The panel only ever shows the secret masked; pasting that
            // masked text back would overwrite the real secret with
            // bullets and every provider call would then 401.
            throw ApiException.badRequest(
                    "That is the masked secret, not the real one — paste the full Velora secret key.");
        }
        if (savingSecret && !VeloraSettingsCrypto.keyUsable(jwtSecret)) {
            throw ApiException.badRequest(
                    "Cannot save the Velora secret on this server — no usable JWT secret is configured. "
                            + "Set JWT_SECRET to a real secret and restart the backend, then save the secret again.");
        }
        String baseUrl = null;
        if (req.baseUrl() != null && !req.baseUrl().isBlank()) {
            baseUrl = req.baseUrl().trim();
            while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://localhost")) {
                throw ApiException.badRequest("Base URL must start with https://");
            }
        }
        String approvedDomain = null;
        if (req.approvedDomain() != null && !req.approvedDomain().isBlank()) {
            approvedDomain = normaliseDomain(req.approvedDomain());
            if (approvedDomain == null || approvedDomain.isBlank()
                    || approvedDomain.contains(" ") || !approvedDomain.contains(".")) {
                throw ApiException.badRequest(
                        "Enter the domain Velora approved for this merchant (e.g. mega-lyart-six.vercel.app).");
            }
        }

        VeloraSettings row = settings.findById(VeloraSettings.SINGLETON_ID)
                .orElseGet(() -> VeloraSettings.builder().id(VeloraSettings.SINGLETON_ID).build());

        if (savingSecret) {
            row.setSecretKeyEncrypted(VeloraSettingsCrypto.encrypt(jwtSecret, req.secretKey().trim()));
        }
        if (approvedDomain != null) {
            row.setApprovedDomain(approvedDomain);
        }
        if (req.enabled() != null) {
            row.setEnabled(req.enabled());
        }
        if (baseUrl != null) {
            row.setBaseUrl(baseUrl);
        }
        row.setUpdatedAt(Instant.now());
        row.setUpdatedBy(updatedBy);
        settings.save(row);
        return maskedView();
    }

    /**
     * Read-only test connection: GET {baseUrl}/payments/verify/<probe>/
     * with the stored secret as Bearer. Never moves money, never returns
     * the secret. NOTE: /businesses/me/ is the dashboard session endpoint
     * (DRF "Token" auth) — a merchant Bearer secret there always reads
     * "Authentication credentials were not provided" even when the key is
     * correct, so it must never be used to test the secret. On the
     * merchant verify endpoint Velora checks the secret first: 401
     * "Invalid secret key." means rejected, while 404 (probe reference
     * unknown) proves the secret was accepted. Failures return
     * {ok:false, message} rather than an HTTP error, per the panel contract.
     */
    public VeloraSettingsDtos.TestConnectionResponse testConnection() {
        Resolved cfg = resolvedOrNull();
        if (cfg == null) {
            return new VeloraSettingsDtos.TestConnectionResponse(false,
                    "The stored Velora secret cannot be decrypted with the current JWT secret — "
                            + "re-save the secret in the super admin panel.");
        }
        if (cfg.secretKey() == null || cfg.secretKey().isBlank()) {
            return new VeloraSettingsDtos.TestConnectionResponse(false,
                    "No Velora secret is set — save one in the super admin panel first.");
        }

        int status;
        String providerMessage = null;
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.baseUrl() + "/payments/verify/crownbet-connection-test/"))
                    .timeout(TEST_CONNECTION_TIMEOUT)
                    .header("Authorization", "Bearer " + cfg.secretKey())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request,
                    HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            status = response.statusCode();
            providerMessage = extractProviderMessage(response.body());
        } catch (Exception e) {
            log.warn("velora test-connection: unreachable cause='{}'", rootMessage(e));
            return new VeloraSettingsDtos.TestConnectionResponse(false,
                    "Could not reach Velora at " + cfg.baseUrl()
                            + " — check the base URL and try again.");
        }

        // 404 = secret accepted, probe reference simply does not exist.
        if ((status >= 200 && status < 300) || status == 404) {
            log.info("velora test-connection: ok");
            String domainNote = cfg.approvedDomain() == null || cfg.approvedDomain().isBlank()
                    ? " Approved domain is not set yet — save it before enabling deposits."
                    : "";
            return new VeloraSettingsDtos.TestConnectionResponse(true,
                    "Connected to Velora." + domainNote);
        }
        String message = switch (status) {
            case 401 -> "Velora is reachable but rejected the secret — check the secret saved in the super admin panel.";
            case 403 -> "Velora refused this secret — the domain may not be approved for this merchant yet.";
            case 404 -> "No merchant endpoint at this base URL — check the base URL (expected "
                    + DEFAULT_BASE_URL + ").";
            case 429 -> "Velora is limiting requests right now — try again in a few minutes.";
            default -> status >= 500
                    ? "Velora failed (HTTP " + status + ") — try again shortly."
                    : "Velora rejected the request (HTTP " + status + ").";
        };
        // Surface Velora's own words + the HTTP status verbatim so a
        // wrong key, unapproved domain and provider outage are never
        // collapsed into one vague "rejected" line.
        String detail = providerMessage != null && !providerMessage.isBlank()
                ? " Velora said: \"" + providerMessage + "\" (HTTP " + status + ")."
                : " (HTTP " + status + ").";
        log.warn("velora test-connection: status={}", status);
        return new VeloraSettingsDtos.TestConnectionResponse(false, message + detail);
    }

    /**
     * Secret as sent in "Authorization: Bearer <secret>": trimmed, with a
     * pasted "Bearer " prefix stripped so the header never doubles it.
     * Null/blank in, empty out (callers assert non-empty before sending).
     */
    static String normaliseSecret(String raw) {
        if (raw == null) return "";
        String secret = raw.trim();
        if (secret.regionMatches(true, 0, "Bearer ", 0, 7)) {
            secret = secret.substring(7).trim();
        }
        return secret;
    }

    /**
     * Approved domain as a bare host: strips scheme, path, port and
     * trailing dots/slashes, lower-cases. "https://mega-lyart-six.vercel.app/"
     * and "mega-lyart-six.vercel.app" both read as the same domain.
     * Null/blank in, null out.
     */
    static String normaliseDomain(String raw) {
        if (raw == null) return null;
        String d = raw.trim().toLowerCase(Locale.ROOT);
        if (d.isBlank()) return null;
        if (d.startsWith("https://")) d = d.substring("https://".length());
        else if (d.startsWith("http://")) d = d.substring("http://".length());
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        int colon = d.indexOf(':');
        if (colon >= 0) d = d.substring(0, colon);
        while (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        return d.isBlank() ? null : d;
    }

    /** error.message / detail / message from a provider JSON body, verbatim. */
    static String extractProviderMessage(String body) {
        if (body == null || body.isBlank()) return null;
        for (String field : new String[] {"message", "detail", "error"}) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"" + field + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                    .matcher(body);
            if (m.find()) {
                String value = m.group(1).replace("\\\"", "\"").replace("\\\\", "\\").trim();
                if (!value.isBlank()) return value;
            }
        }
        return null;
    }

    private static String rootMessage(Exception e) {
        String last = null;
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) last = t.getMessage();
            t = t.getCause();
        }
        return last;
    }
}
