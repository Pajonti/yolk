package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.SessionRevocations;
import eu.pajonti.yolk.jooq.tables.UserSessions;
import eu.pajonti.yolk.jooq.tables.records.UserSessionsRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * BFF cookie session manager:
 * - Access cookie (`yolk_session`): HMAC-SHA256 signed `v1.<userId>.<sessionId>.<epoch>.<exp>.<sig>` (HttpOnly, SameSite=Lax).
 * - Refresh cookie (`yolk_refresh`): rotated on refresh with a configurable 10-minute grace window (last_refresh_token_hash).
 * - Double-submit CSRF cookie (`yolk_csrf`): JS-readable, matched against `X-CSRF-Token` header on mutations.
 */
@Service
public class SessionService {

    public static final String COOKIE_SESSION = "yolk_session";
    public static final String COOKIE_REFRESH = "yolk_refresh";
    public static final String COOKIE_CSRF = "yolk_csrf";

    public record IssuedSession(
            String sessionId,
            String accessCookieValue,
            String refreshTokenValue,
            String csrfTokenValue,
            Duration accessMaxAge,
            Duration refreshMaxAge
    ) {}

    public record SessionView(
            String id,
            String deviceLabel,
            String userAgent,
            String ipAddress,
            boolean rememberMe,
            boolean current,
            String lastUsedAt,
            String expiresAt,
            String createdAt
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final UserService userService;
    private final YolkProperties properties;

    public SessionService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            UserService userService,
            YolkProperties properties
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.userService = userService;
        this.properties = properties;
    }

    @Transactional
    public IssuedSession createSession(UsersRecord user, boolean rememberMe, String ipAddress, String userAgent) {
        String sessionId = UUID.randomUUID().toString();
        String refreshToken = crypto.randomToken(32);
        String csrfToken = crypto.randomToken(24);
        Instant now = Instant.now();

        Duration accessTtl = Duration.ofHours(Math.max(1, properties.auth().sessionShortHours()));
        Duration refreshTtl = rememberMe
                ? Duration.ofDays(Math.max(1, properties.auth().sessionRememberDays()))
                : Duration.ofHours(Math.max(12, properties.auth().sessionShortHours() * 2L));

        Instant accessExp = now.plus(accessTtl);
        Instant refreshExp = now.plus(refreshTtl);

        writeDsl.insertInto(UserSessions.USER_SESSIONS)
                .set(UserSessions.USER_SESSIONS.ID, sessionId)
                .set(UserSessions.USER_SESSIONS.USER_ID, user.getId())
                .set(UserSessions.USER_SESSIONS.REFRESH_TOKEN_HASH, crypto.sha256Hex(refreshToken))
                .set(UserSessions.USER_SESSIONS.SESSION_EPOCH, user.getSessionEpoch())
                .set(UserSessions.USER_SESSIONS.USER_AGENT, truncate(userAgent, 512))
                .set(UserSessions.USER_SESSIONS.DEVICE_LABEL, deriveDeviceLabel(userAgent))
                .set(UserSessions.USER_SESSIONS.IP_ADDRESS, truncate(ipAddress, 128))
                .set(UserSessions.USER_SESSIONS.REMEMBER_ME, rememberMe ? 1 : 0)
                .set(UserSessions.USER_SESSIONS.EXPIRES_AT, refreshExp.toString())
                .set(UserSessions.USER_SESSIONS.LAST_USED_AT, now.toString())
                .set(UserSessions.USER_SESSIONS.CREATED_AT, now.toString())
                .execute();

        String accessCookie = signAccessToken(user.getId(), sessionId, user.getSessionEpoch(), accessExp);
        return new IssuedSession(sessionId, accessCookie, refreshToken, csrfToken, accessTtl, refreshTtl);
    }

    public Optional<YolkPrincipal> authenticateCookie(String accessCookieValue) {
        if (accessCookieValue == null || accessCookieValue.isBlank()) {
            return Optional.empty();
        }
        String[] parts = accessCookieValue.split("\\.");
        if (parts.length != 6 || !"v1".equals(parts[0])) {
            return Optional.empty();
        }
        String payload = parts[0] + "." + parts[1] + "." + parts[2] + "." + parts[3] + "." + parts[4];
        if (!crypto.verifyHmacSha256(payload, parts[5])) {
            return Optional.empty();
        }

        String userId = parts[1];
        String sessionId = parts[2];
        int tokenEpoch;
        long expEpochSec;
        try {
            tokenEpoch = Integer.parseInt(parts[3]);
            expEpochSec = Long.parseLong(parts[4]);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        if (Instant.now().getEpochSecond() >= expEpochSec) {
            return Optional.empty();
        }

        // Check explicit revocation denylist
        String tokenHash = crypto.sha256Hex(accessCookieValue);
        boolean revoked = readDsl.fetchExists(
                readDsl.selectOne().from(SessionRevocations.SESSION_REVOCATIONS)
                        .where(SessionRevocations.SESSION_REVOCATIONS.TOKEN_HASH.eq(tokenHash))
        );
        if (revoked) {
            return Optional.empty();
        }

        // Verify session still exists and user is active with matching session_epoch
        Optional<UserSessionsRecord> sessionOpt = readDsl.selectFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.ID.eq(sessionId)
                        .and(UserSessions.USER_SESSIONS.USER_ID.eq(userId)))
                .fetchOptional();
        if (sessionOpt.isEmpty()) {
            return Optional.empty();
        }

        Optional<UsersRecord> userOpt = userService.findRecordById(userId);
        if (userOpt.isEmpty()) {
            return Optional.empty();
        }
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getSessionEpoch() != tokenEpoch) {
            return Optional.empty();
        }

        return Optional.of(userService.toPrincipal(user, sessionId, YolkPrincipal.AuthSource.COOKIE));
    }

    /**
     * Rotates the refresh token while honoring the 10-minute grace window on last_refresh_token_hash
     * (prevents race-condition logouts from concurrent browser tabs or mobile requests).
     */
    @Transactional
    public Optional<IssuedSession> rotateRefreshToken(String rawRefreshToken, String ipAddress, String userAgent) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return Optional.empty();
        }
        String hash = crypto.sha256Hex(rawRefreshToken);
        Instant now = Instant.now();

        Optional<UserSessionsRecord> currentMatch = readDsl.selectFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.REFRESH_TOKEN_HASH.eq(hash))
                .fetchOptional();

        boolean withinGrace = false;
        UserSessionsRecord session;
        if (currentMatch.isPresent()) {
            session = currentMatch.get();
        } else {
            Optional<UserSessionsRecord> graceMatch = readDsl.selectFrom(UserSessions.USER_SESSIONS)
                    .where(UserSessions.USER_SESSIONS.LAST_REFRESH_TOKEN_HASH.eq(hash))
                    .fetchOptional();
            if (graceMatch.isEmpty()) {
                return Optional.empty();
            }
            session = graceMatch.get();
            if (session.getLastRefreshGraceUntil() == null || Instant.parse(session.getLastRefreshGraceUntil()).isBefore(now)) {
                return Optional.empty();
            }
            withinGrace = true;
        }

        if (Instant.parse(session.getExpiresAt()).isBefore(now)) {
            writeDsl.deleteFrom(UserSessions.USER_SESSIONS).where(UserSessions.USER_SESSIONS.ID.eq(session.getId())).execute();
            return Optional.empty();
        }

        Optional<UsersRecord> userOpt = userService.findRecordById(session.getUserId());
        if (userOpt.isEmpty()) {
            return Optional.empty();
        }
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getSessionEpoch() != session.getSessionEpoch()) {
            return Optional.empty();
        }

        Duration accessTtl = Duration.ofHours(Math.max(1, properties.auth().sessionShortHours()));
        Duration remainingRefresh = Duration.between(now, Instant.parse(session.getExpiresAt()));
        String csrfToken = crypto.randomToken(24);
        String newAccessCookie = signAccessToken(user.getId(), session.getId(), user.getSessionEpoch(), now.plus(accessTtl));

        String nextRefreshToken = rawRefreshToken;
        if (!withinGrace) {
            nextRefreshToken = crypto.randomToken(32);
            Instant graceUntil = now.plus(Duration.ofMinutes(Math.max(1, properties.auth().refreshGraceMinutes())));
            writeDsl.update(UserSessions.USER_SESSIONS)
                    .set(UserSessions.USER_SESSIONS.LAST_REFRESH_TOKEN_HASH, session.getRefreshTokenHash())
                    .set(UserSessions.USER_SESSIONS.LAST_REFRESH_GRACE_UNTIL, graceUntil.toString())
                    .set(UserSessions.USER_SESSIONS.REFRESH_TOKEN_HASH, crypto.sha256Hex(nextRefreshToken))
                    .set(UserSessions.USER_SESSIONS.LAST_USED_AT, now.toString())
                    .set(UserSessions.USER_SESSIONS.IP_ADDRESS, truncate(ipAddress, 128))
                    .where(UserSessions.USER_SESSIONS.ID.eq(session.getId()))
                    .execute();
        }

        return Optional.of(new IssuedSession(session.getId(), newAccessCookie, nextRefreshToken, csrfToken, accessTtl, remainingRefresh));
    }

    @Transactional
    public void revokeSession(String userId, String sessionId, String currentAccessCookie) {
        writeDsl.deleteFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.ID.eq(sessionId)
                        .and(UserSessions.USER_SESSIONS.USER_ID.eq(userId)))
                .execute();
        if (currentAccessCookie != null && !currentAccessCookie.isBlank()) {
            addRevocationEntry(currentAccessCookie);
        }
    }

    @Transactional
    public void revokeAllForUser(String userId, String currentAccessCookie) {
        writeDsl.deleteFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.USER_ID.eq(userId))
                .execute();
        if (currentAccessCookie != null && !currentAccessCookie.isBlank()) {
            addRevocationEntry(currentAccessCookie);
        }
    }

    public List<SessionView> listUserSessions(String userId, String currentSessionId) {
        return readDsl.selectFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.USER_ID.eq(userId))
                .orderBy(UserSessions.USER_SESSIONS.LAST_USED_AT.desc())
                .fetch(r -> new SessionView(
                        r.getId(),
                        r.getDeviceLabel(),
                        r.getUserAgent(),
                        r.getIpAddress(),
                        r.getRememberMe() == 1,
                        r.getId().equals(currentSessionId),
                        r.getLastUsedAt(),
                        r.getExpiresAt(),
                        r.getCreatedAt()
                ));
    }

    public void writeAuthCookies(HttpServletRequest req, HttpServletResponse resp, IssuedSession session) {
        boolean secure = properties.auth().cookieSecure() || req.isSecure();
        String basePath = req.getContextPath().isEmpty() ? "/" : req.getContextPath();

        ResponseCookie access = ResponseCookie.from(COOKIE_SESSION, session.accessCookieValue())
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path(basePath)
                .maxAge(session.accessMaxAge())
                .build();

        ResponseCookie refresh = ResponseCookie.from(COOKIE_REFRESH, session.refreshTokenValue())
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path(basePath)
                .maxAge(session.refreshMaxAge())
                .build();

        ResponseCookie csrf = ResponseCookie.from(COOKIE_CSRF, session.csrfTokenValue())
                .httpOnly(false)
                .secure(secure)
                .sameSite("Lax")
                .path(basePath)
                .maxAge(session.refreshMaxAge())
                .build();

        resp.addHeader(HttpHeaders.SET_COOKIE, access.toString());
        resp.addHeader(HttpHeaders.SET_COOKIE, refresh.toString());
        resp.addHeader(HttpHeaders.SET_COOKIE, csrf.toString());
    }

    public void clearAuthCookies(HttpServletRequest req, HttpServletResponse resp) {
        boolean secure = properties.auth().cookieSecure() || req.isSecure();
        String basePath = req.getContextPath().isEmpty() ? "/" : req.getContextPath();
        for (String name : List.of(COOKIE_SESSION, COOKIE_REFRESH, COOKIE_CSRF)) {
            ResponseCookie cleared = ResponseCookie.from(name, "")
                    .httpOnly(!COOKIE_CSRF.equals(name))
                    .secure(secure)
                    .sameSite("Lax")
                    .path(basePath)
                    .maxAge(0)
                    .build();
            resp.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
        }
    }

    public static String extractCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    @Scheduled(cron = "0 30 0 * * *")
    public void purgeExpiredSessions() {
        String now = Instant.now().toString();
        writeDsl.deleteFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.EXPIRES_AT.lt(now))
                .execute();
        writeDsl.deleteFrom(SessionRevocations.SESSION_REVOCATIONS)
                .where(SessionRevocations.SESSION_REVOCATIONS.EXPIRES_AT.lt(now))
                .execute();
    }

    private void addRevocationEntry(String accessCookieValue) {
        Instant now = Instant.now();
        Instant expires = now.plus(Duration.ofHours(Math.max(1, properties.auth().sessionShortHours())));
        writeDsl.insertInto(SessionRevocations.SESSION_REVOCATIONS)
                .set(SessionRevocations.SESSION_REVOCATIONS.TOKEN_HASH, crypto.sha256Hex(accessCookieValue))
                .set(SessionRevocations.SESSION_REVOCATIONS.EXPIRES_AT, expires.toString())
                .set(SessionRevocations.SESSION_REVOCATIONS.REVOKED_AT, now.toString())
                .onConflict(SessionRevocations.SESSION_REVOCATIONS.TOKEN_HASH)
                .doNothing()
                .execute();
    }

    private String signAccessToken(String userId, String sessionId, int epoch, Instant expiresAt) {
        String payload = "v1." + userId + "." + sessionId + "." + epoch + "." + expiresAt.getEpochSecond();
        return payload + "." + crypto.hmacSha256Base64Url(payload);
    }

    private String deriveDeviceLabel(String ua) {
        if (ua == null || ua.isBlank()) {
            return "Unknown client";
        }
        String lower = ua.toLowerCase();
        String browser = lower.contains("firefox") ? "Firefox"
                : lower.contains("edg/") ? "Edge"
                : lower.contains("chrome") ? "Chrome"
                : lower.contains("safari") ? "Safari"
                : "HTTP Client";
        String os = lower.contains("android") ? "Android"
                : (lower.contains("iphone") || lower.contains("ipad")) ? "iOS"
                : lower.contains("mac os") ? "macOS"
                : lower.contains("windows") ? "Windows"
                : lower.contains("linux") ? "Linux"
                : "Other";
        return browser + " on " + os;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
