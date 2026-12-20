package eu.pajonti.yolk.protocols.eink;

import eu.pajonti.yolk.jooq.tables.RemoteAuthTokens;
import eu.pajonti.yolk.jooq.tables.records.RemoteAuthTokensRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Magic Link / QR Code Remote Login service for E-Ink e-readers (REQ-12-08):
 * 1. E-reader calls init() -> gets 6-char human code + pollSecret + crisp SVG QR code (10 min TTL).
 * 2. User scans QR or opens /account/remote-approve on smartphone and calls approve(code).
 * 3. E-reader polls poll(code, pollSecret) -> single-use APPROVED -> CONSUMED transition issuing real BFF cookies.
 */
@Service
public class RemoteAuthService {

    private static final String CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record RemoteInitResponse(
            String id,
            String code,
            String pollSecret,
            String approveUrl,
            String qrSvg,
            String expiresAt
    ) {}

    public record RemoteApproveResponse(
            String code,
            String status,
            String deviceLabel,
            String approvedAt
    ) {}

    public record RemotePollOutcome(
            String status,
            boolean authenticated,
            String username,
            SessionService.IssuedSession issuedSession
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final SettingsRegistry settingsRegistry;
    private final SecretCryptoService crypto;
    private final UserService userService;
    private final SessionService sessionService;
    private final AuditService auditService;

    public RemoteAuthService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            SettingsRegistry settingsRegistry,
            SecretCryptoService crypto,
            UserService userService,
            SessionService sessionService,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.settingsRegistry = settingsRegistry;
        this.crypto = crypto;
        this.userService = userService;
        this.sessionService = sessionService;
        this.auditService = auditService;
    }

    @Transactional
    public RemoteInitResponse init(String baseUrl, String deviceLabel, String ipAddress) {
        assertLiteEnabled();
        String code = generateUniqueCode();
        String pollSecret = crypto.randomToken(24);
        String secretHash = crypto.sha256Hex(pollSecret);
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        String expiresAt = now.plus(10, ChronoUnit.MINUTES).toString();

        writeDsl.insertInto(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.ID, id)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.CODE, code)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.SECRET_HASH, secretHash)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS, "PENDING")
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.DEVICE_LABEL, deviceLabel != null ? deviceLabel.trim() : "E-Ink Reader")
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.IP_ADDRESS, ipAddress)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.EXPIRES_AT, expiresAt)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.CREATED_AT, now.toString())
                .execute();

        String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String approveUrl = cleanBase + "/account/remote-approve?code=" + code;
        String qrSvg = QrSvgGenerator.renderSvg(approveUrl);
        return new RemoteInitResponse(id, code, pollSecret, approveUrl, qrSvg, expiresAt);
    }

    @Transactional
    public RemoteApproveResponse approve(YolkPrincipal principal, String rawCode) {
        assertLiteEnabled();
        if (rawCode == null || rawCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "6-character remote login code is required");
        }
        String code = rawCode.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        RemoteAuthTokensRecord rec = writeDsl.selectFrom(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.CODE.eq(code))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Remote login code not found");
        }
        if (Instant.now().isAfter(Instant.parse(rec.getExpiresAt()))) {
            writeDsl.update(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                    .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS, "EXPIRED")
                    .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.ID.eq(rec.getId()))
                    .execute();
            throw new ResponseStatusException(HttpStatus.GONE, "Remote login code has expired");
        }
        if (!"PENDING".equals(rec.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Remote login code was already " + rec.getStatus().toLowerCase(Locale.ROOT));
        }

        String now = Instant.now().toString();
        writeDsl.update(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.USER_ID, principal.userId())
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS, "APPROVED")
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.APPROVED_AT, now)
                .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.ID.eq(rec.getId()))
                .execute();

        auditService.record(AuditAction.REMOTE_AUTH_APPROVED, "SUCCESS", principal, "remote_auth_token", rec.getId(),
                rec.getIpAddress(), rec.getDeviceLabel(), Map.of("code", code));

        return new RemoteApproveResponse(code, "APPROVED", rec.getDeviceLabel(), now);
    }

    @Transactional
    public RemotePollOutcome poll(String rawCode, String pollSecret, String ipAddress, String userAgent) {
        assertLiteEnabled();
        if (rawCode == null || pollSecret == null || rawCode.isBlank() || pollSecret.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "code and pollSecret are required");
        }
        String code = rawCode.trim().toUpperCase(Locale.ROOT);
        String secretHash = crypto.sha256Hex(pollSecret.trim());
        RemoteAuthTokensRecord rec = writeDsl.selectFrom(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.CODE.eq(code))
                .and(RemoteAuthTokens.REMOTE_AUTH_TOKENS.SECRET_HASH.eq(secretHash))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Invalid remote auth token");
        }
        if ("CONSUMED".equals(rec.getStatus())) {
            return new RemotePollOutcome("CONSUMED", false, null, null);
        }
        if (Instant.now().isAfter(Instant.parse(rec.getExpiresAt()))) {
            writeDsl.update(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                    .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS, "EXPIRED")
                    .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.ID.eq(rec.getId()))
                    .execute();
            return new RemotePollOutcome("EXPIRED", false, null, null);
        }
        if ("PENDING".equals(rec.getStatus())) {
            return new RemotePollOutcome("PENDING", false, null, null);
        }
        if (!"APPROVED".equals(rec.getStatus()) || rec.getUserId() == null) {
            return new RemotePollOutcome(rec.getStatus(), false, null, null);
        }

        // Single-use atomic transition APPROVED -> CONSUMED
        int updated = writeDsl.update(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                .set(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS, "CONSUMED")
                .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.ID.eq(rec.getId()))
                .and(RemoteAuthTokens.REMOTE_AUTH_TOKENS.STATUS.eq("APPROVED"))
                .execute();
        if (updated == 0) {
            return new RemotePollOutcome("CONSUMED", false, null, null);
        }

        Optional<UsersRecord> userOpt = userService.findRecordById(rec.getUserId());
        if (userOpt.isEmpty() || userOpt.get().getIsActive() != 1 || userOpt.get().getIsLocked() == 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Approved user is no longer active");
        }
        UsersRecord user = userOpt.get();
        SessionService.IssuedSession session = sessionService.createSession(
                user, true, ipAddress, userAgent != null ? userAgent : rec.getDeviceLabel()
        );
        return new RemotePollOutcome("APPROVED", true, user.getUsername(), session);
    }

    public boolean isLiteEnabled() {
        return settingsRegistry.getBoolean("eink.lite_enabled");
    }

    public void assertLiteEnabled() {
        if (!isLiteEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "E-Ink Lite mode is disabled");
        }
    }

    private String generateUniqueCode() {
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder(6);
            for (int i = 0; i < 6; i++) {
                sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
            }
            String candidate = sb.toString();
            if (!readDsl.fetchExists(readDsl.selectOne().from(RemoteAuthTokens.REMOTE_AUTH_TOKENS)
                    .where(RemoteAuthTokens.REMOTE_AUTH_TOKENS.CODE.eq(candidate)))) {
                return candidate;
            }
        }
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
    }
}
