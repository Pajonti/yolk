package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.AbsTokensRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.*;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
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
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Dedicated Bearer token lifecycle & authentication service for the Audiobookshelf-compatible REST adapter (/abs).
 * - Uses Argon2id verifyOrDummy (anti-enumeration)
 * - Strictly enforces abs.adapter_enabled, active/unlocked user, CAN_LISTEN, blocks REQUESTER (403), and validates session_epoch
 */
@Service
public class AbsTokenService {

    private static final SecureRandom RNG = new SecureRandom();
    private static final Duration TOKEN_TTL = Duration.ofDays(90);

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final UserService userService;
    private final Argon2PasswordService passwordService;
    private final LibraryService libraryService;
    private final SettingsRegistry settingsRegistry;
    private final AuditService auditService;

    public AbsTokenService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            UserService userService,
            Argon2PasswordService passwordService,
            LibraryService libraryService,
            SettingsRegistry settingsRegistry,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.userService = userService;
        this.passwordService = passwordService;
        this.libraryService = libraryService;
        this.settingsRegistry = settingsRegistry;
        this.auditService = auditService;
    }

    public boolean isAdapterEnabled() {
        return settingsRegistry.getBoolean("abs.adapter_enabled");
    }

    public record AbsAuthResult(
            String rawToken,
            YolkPrincipal principal,
            UsersRecord userRecord
    ) {}

    public enum TokenError {
        NONE,
        DISABLED,
        INVALID,
        FORBIDDEN_REQUESTER,
        FORBIDDEN_NO_LISTEN
    }

    public record TokenResolution(
            YolkPrincipal principal,
            String rawToken,
            TokenError error
    ) {}

    @Transactional
    public AbsAuthResult login(String username, String password, String deviceName, String ip, String userAgent) {
        if (!isAdapterEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Audiobookshelf adapter is disabled");
        }
        Optional<UsersRecord> userOpt = userService.findRecordByUsername(username);
        String hash = userOpt.map(UsersRecord::getPasswordHash).orElse(null);
        boolean ok = passwordService.verifyOrDummy(password, hash);
        if (!ok || userOpt.isEmpty()) {
            auditService.record(AuditAction.ABS_LOGIN_FAILED, "WARN", null, "USER", username, ip, userAgent,
                    Map.of("reason", "invalid_credentials"));
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
        }
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getIsLocked() == 1) {
            auditService.record(AuditAction.ABS_LOGIN_FAILED, "WARN", null, "USER", user.getId(), ip, userAgent,
                    Map.of("reason", "inactive_or_locked"));
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User account is inactive or locked");
        }

        YolkPrincipal principal = userService.toPrincipal(user, null, YolkPrincipal.AuthSource.API_KEY);
        if (principal.isRequesterOnly()) {
            auditService.record(AuditAction.ABS_LOGIN_FAILED, "WARN", principal, "USER", user.getId(), ip, userAgent,
                    Map.of("reason", "requester_forbidden"));
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requester accounts cannot access /abs");
        }
        if (!principal.has(Permission.CAN_LISTEN)) {
            auditService.record(AuditAction.ABS_LOGIN_FAILED, "WARN", principal, "USER", user.getId(), ip, userAgent,
                    Map.of("reason", "missing_can_listen"));
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_LISTEN permission");
        }

        byte[] rawBytes = new byte[32];
        RNG.nextBytes(rawBytes);
        String rawToken = "yolk_abs_" + HexFormat.of().formatHex(rawBytes);
        String tokenHash = KoReaderPartialMd5.computeSha256(rawToken.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String now = Instant.now().toString();
        String expiresAt = Instant.now().plus(TOKEN_TTL).toString();
        String tokenId = UUID.randomUUID().toString();

        writeDsl.insertInto(AbsTokens.ABS_TOKENS)
                .set(AbsTokens.ABS_TOKENS.ID, tokenId)
                .set(AbsTokens.ABS_TOKENS.USER_ID, user.getId())
                .set(AbsTokens.ABS_TOKENS.TOKEN_HASH, tokenHash)
                .set(AbsTokens.ABS_TOKENS.SESSION_EPOCH, user.getSessionEpoch())
                .set(AbsTokens.ABS_TOKENS.DEVICE_NAME, deviceName == null ? "ABS Client" : deviceName)
                .set(AbsTokens.ABS_TOKENS.EXPIRES_AT, expiresAt)
                .set(AbsTokens.ABS_TOKENS.LAST_USED_AT, now)
                .set(AbsTokens.ABS_TOKENS.CREATED_AT, now)
                .execute();

        YolkPrincipal boundPrincipal = userService.toPrincipal(user, tokenId, YolkPrincipal.AuthSource.API_KEY);
        auditService.record(AuditAction.ABS_LOGIN_SUCCESS, "INFO", boundPrincipal, "ABS_TOKEN", tokenId, ip, userAgent,
                Map.of("deviceName", deviceName == null ? "ABS Client" : deviceName));
        return new AbsAuthResult(rawToken, boundPrincipal, user);
    }

    public TokenResolution resolveToken(String rawToken) {
        if (!isAdapterEnabled()) {
            return new TokenResolution(null, null, TokenError.DISABLED);
        }
        if (rawToken == null || rawToken.isBlank()) {
            return new TokenResolution(null, null, TokenError.INVALID);
        }
        String hash = KoReaderPartialMd5.computeSha256(rawToken.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AbsTokensRecord tok = readDsl.selectFrom(AbsTokens.ABS_TOKENS)
                .where(AbsTokens.ABS_TOKENS.TOKEN_HASH.eq(hash))
                .fetchOne();
        if (tok == null) {
            return new TokenResolution(null, null, TokenError.INVALID);
        }
        try {
            if (Instant.parse(tok.getExpiresAt()).isBefore(Instant.now())) {
                return new TokenResolution(null, null, TokenError.INVALID);
            }
        } catch (Exception ignored) {}

        Optional<UsersRecord> userOpt = userService.findRecordById(tok.getUserId());
        if (userOpt.isEmpty()) {
            return new TokenResolution(null, null, TokenError.INVALID);
        }
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getIsLocked() == 1) {
            return new TokenResolution(null, null, TokenError.INVALID);
        }
        if (!Objects.equals(user.getSessionEpoch(), tok.getSessionEpoch())) {
            return new TokenResolution(null, null, TokenError.INVALID);
        }

        YolkPrincipal principal = userService.toPrincipal(user, tok.getId(), YolkPrincipal.AuthSource.API_KEY);
        if (principal.isRequesterOnly()) {
            return new TokenResolution(null, null, TokenError.FORBIDDEN_REQUESTER);
        }
        if (!principal.has(Permission.CAN_LISTEN)) {
            return new TokenResolution(null, null, TokenError.FORBIDDEN_NO_LISTEN);
        }
        return new TokenResolution(principal, rawToken.trim(), TokenError.NONE);
    }

    @Transactional
    public void revokeToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return;
        String hash = KoReaderPartialMd5.computeSha256(rawToken.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writeDsl.deleteFrom(AbsTokens.ABS_TOKENS)
                .where(AbsTokens.ABS_TOKENS.TOKEN_HASH.eq(hash))
                .execute();
    }

    public Map<String, Object> buildAbsUserPayload(YolkPrincipal principal, String rawToken) {
        Set<String> accessibleLibs = libraryService.resolveAccessibleLibraryIds(principal);

        List<Map<String, Object>> mediaProgress = new ArrayList<>();
        // Audiobook progress from user_file_progress + user_work_progress
        var workProgs = readDsl.select(
                        UserFileProgress.USER_FILE_PROGRESS.WORK_ID,
                        UserFileProgress.USER_FILE_PROGRESS.CURRENT_TIME_SECONDS,
                        UserFileProgress.USER_FILE_PROGRESS.DURATION_SECONDS,
                        UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT,
                        UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT
                )
                .from(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.SOURCE.eq("AUDIO"))
                .fetch();
        for (var r : workProgs) {
            double cur = r.value2() == null ? 0.0 : r.value2();
            double dur = r.value3() == null ? 0.0 : r.value3();
            double pct = r.value4() == null ? 0.0 : r.value4();
            long ts = parseEpochMs(r.value5());
            Map<String, Object> mp = new LinkedHashMap<>();
            mp.put("id", r.value1());
            mp.put("libraryItemId", r.value1());
            mp.put("episodeId", null);
            mp.put("duration", dur);
            mp.put("progress", Math.min(1.0, Math.max(0.0, pct / 100.0)));
            mp.put("currentTime", cur);
            mp.put("isFinished", pct >= 98.5);
            mp.put("hideFromContinueListening", false);
            mp.put("lastUpdate", ts);
            mp.put("startedAt", ts);
            mediaProgress.add(mp);
        }

        // Podcast episode progress
        var epProgs = readDsl.select(
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID,
                        PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID,
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.CURRENT_TIME_SECONDS,
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.DURATION_SECONDS,
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.PROGRESS_PERCENT,
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.IS_FINISHED,
                        UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT
                )
                .from(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                .join(PodcastEpisodes.PODCAST_EPISODES).on(PodcastEpisodes.PODCAST_EPISODES.ID.eq(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID))
                .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(principal.userId()))
                .fetch();
        for (var r : epProgs) {
            long ts = parseEpochMs(r.value7());
            Map<String, Object> mp = new LinkedHashMap<>();
            mp.put("id", r.value2() + "-" + r.value1());
            mp.put("libraryItemId", r.value2());
            mp.put("episodeId", r.value1());
            mp.put("duration", r.value4());
            mp.put("progress", Math.min(1.0, Math.max(0.0, r.value5() / 100.0)));
            mp.put("currentTime", r.value3());
            mp.put("isFinished", r.value6() == 1);
            mp.put("hideFromContinueListening", false);
            mp.put("lastUpdate", ts);
            mp.put("startedAt", ts);
            mediaProgress.add(mp);
        }

        // Audio bookmarks from notebook_entries (anchor_type = 'AUDIO_MS')
        List<Map<String, Object>> bookmarks = new ArrayList<>();
        var bmRows = readDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId()))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE.eq("AUDIO_MS"))
                .fetch();
        for (var b : bmRows) {
            double sec = 0.0;
            try {
                sec = Long.parseLong(b.getAnchorValue()) / 1000.0;
            } catch (Exception ignored) {}
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("libraryItemId", b.getWorkId());
            bm.put("time", sec);
            bm.put("title", b.getSelectedText() != null ? b.getSelectedText() : "Bookmark");
            bm.put("createdAt", parseEpochMs(b.getCreatedAt()));
            bookmarks.add(bm);
        }

        Map<String, Object> perms = new LinkedHashMap<>();
        perms.put("download", principal.has(Permission.CAN_DOWNLOAD));
        perms.put("update", principal.has(Permission.CAN_EDIT_METADATA));
        perms.put("delete", principal.has(Permission.CAN_DELETE_BOOK));
        perms.put("upload", principal.has(Permission.CAN_UPLOAD));
        perms.put("accessAllLibraries", principal.isAdmin());
        perms.put("accessAllTags", true);
        perms.put("accessExplicitContent", true);

        Map<String, Object> userMap = new LinkedHashMap<>();
        userMap.put("id", principal.userId());
        userMap.put("username", principal.username());
        userMap.put("email", principal.email());
        userMap.put("type", principal.isAdmin() ? "admin" : "user");
        if (rawToken != null) {
            userMap.put("token", rawToken);
        }
        userMap.put("mediaProgress", mediaProgress);
        userMap.put("bookmarks", bookmarks);
        userMap.put("isActive", true);
        userMap.put("isLocked", false);
        userMap.put("permissions", perms);
        userMap.put("librariesAccessible", new ArrayList<>(accessibleLibs));
        return userMap;
    }

    public static long parseEpochMs(String iso) {
        if (iso == null || iso.isBlank()) return System.currentTimeMillis();
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }
}
