package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Audiobookshelf-compatible authentication & user endpoints under /abs (Plappa, ShelfPlayer, Lissen, AudioBooth).
 */
@RestController
@RequestMapping("/abs")
@Hidden
public class AbsAuthController {

    public static final String ATTR_ABS_RAW_TOKEN = "yolk.abs.rawToken";

    private final AbsTokenService tokenService;
    private final AbsPayloadMapper mapper;
    private final LibraryService libraryService;
    private final CatalogSecurityScope securityScope;
    private final YolkProperties properties;
    private final DSLContext readDsl;

    public AbsAuthController(
            AbsTokenService tokenService,
            AbsPayloadMapper mapper,
            LibraryService libraryService,
            CatalogSecurityScope securityScope,
            YolkProperties properties,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.tokenService = tokenService;
        this.mapper = mapper;
        this.libraryService = libraryService;
        this.securityScope = securityScope;
        this.properties = properties;
        this.readDsl = readDsl;
    }

    @GetMapping("/ping")
    public Map<String, Object> ping() {
        return Map.of("success", true);
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("app", "audiobookshelf");
        res.put("serverVersion", "2.19.0");
        res.put("isInit", true);
        res.put("language", "en");
        res.put("authMethods", List.of("local"));
        res.put("ConfigPath", "/config");
        res.put("yolkVersion", properties.version());
        return res;
    }

    public record AbsLoginBody(String username, String password) {}

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody AbsLoginBody body, HttpServletRequest req) {
        String ua = req.getHeader("User-Agent");
        var res = tokenService.login(
                body != null ? body.username() : null,
                body != null ? body.password() : null,
                ua, req.getRemoteAddr(), ua
        );
        return buildAuthEnvelope(res.principal(), res.rawToken());
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest req) {
        String raw = extractBearer(req);
        tokenService.revokeToken(raw);
        return ResponseEntity.ok(Map.of("success", true));
    }

    @PostMapping("/api/authorize")
    public Map<String, Object> authorize(HttpServletRequest req) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        String raw = (String) req.getAttribute(ATTR_ABS_RAW_TOKEN);
        return buildAuthEnvelope(p, raw);
    }

    @GetMapping("/api/me")
    public Map<String, Object> me(HttpServletRequest req) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        String raw = (String) req.getAttribute(ATTR_ABS_RAW_TOKEN);
        return tokenService.buildAbsUserPayload(p, raw);
    }

    @GetMapping("/api/me/items-in-progress")
    public Map<String, Object> itemsInProgress() {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        List<String> workIds = readDsl.select(UserFileProgress.USER_FILE_PROGRESS.WORK_ID)
                .from(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(p.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.SOURCE.eq("AUDIO"))
                .and(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT.gt(0.0))
                .and(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT.lt(98.5))
                .orderBy(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT.desc())
                .limit(25)
                .fetchInto(String.class);

        List<Map<String, Object>> items = new ArrayList<>();
        for (String wid : workIds) {
            var w = readDsl.selectFrom(Works.WORKS)
                    .where(Works.WORKS.ID.eq(wid).and(securityScope.visibleWorksCondition(p)))
                    .fetchOne();
            if (w == null) continue;
            var mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(wid))
                    .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                    .limit(1).fetchOne();
            if (mf != null) {
                items.add(mapper.mapWorkItem(p, w, mf, true));
            }
        }
        return Map.of("libraryItems", items);
    }

    @GetMapping("/api/me/listening-sessions")
    public Map<String, Object> listeningSessions(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int itemsPerPage
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        int cap = Math.clamp(itemsPerPage, 1, 100);
        int offset = Math.max(0, page) * cap;

        int total = readDsl.selectCount().from(PlaybackSessions.PLAYBACK_SESSIONS)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID.eq(p.userId()))
                .fetchOneInto(Integer.class);

        var rows = readDsl.selectFrom(PlaybackSessions.PLAYBACK_SESSIONS)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID.eq(p.userId()))
                .orderBy(PlaybackSessions.PLAYBACK_SESSIONS.UPDATED_AT.desc())
                .limit(cap).offset(offset).fetch();

        List<Map<String, Object>> sessions = new ArrayList<>();
        for (var r : rows) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", r.getId());
            s.put("userId", r.getUserId());
            s.put("libraryItemId", r.getWorkId() != null ? r.getWorkId() : r.getPodcastEpisodeId());
            s.put("episodeId", r.getPodcastEpisodeId());
            s.put("mediaType", "PODCAST_EPISODE".equals(r.getItemType()) ? "podcast" : "book");
            s.put("timeListening", r.getTimeListeningSeconds());
            s.put("startTime", r.getStartTimeSeconds());
            s.put("currentTime", r.getCurrentTimeSeconds());
            s.put("duration", r.getDurationSeconds());
            s.put("startedAt", AbsTokenService.parseEpochMs(r.getStartedAt()));
            s.put("updatedAt", AbsTokenService.parseEpochMs(r.getUpdatedAt()));
            sessions.add(s);
        }
        int numPages = (int) Math.ceil(total / (double) cap);
        return Map.of("total", total, "numPages", numPages, "page", page, "itemsPerPage", cap, "sessions", sessions);
    }

    private Map<String, Object> buildAuthEnvelope(YolkPrincipal principal, String rawToken) {
        var libs = libraryService.listAccessible(principal).stream()
                .filter(l -> Set.of("AUDIOBOOK", "MIXED", "PODCAST").contains(l.mediaType()))
                .toList();
        String defaultLibId = libs.isEmpty() ? null : libs.getFirst().id();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("user", tokenService.buildAbsUserPayload(principal, rawToken));
        res.put("userDefaultLibraryId", defaultLibId);
        res.put("serverSettings", Map.of(
                "id", "yolk-abs-server",
                "version", "2.19.0",
                "sortingIgnorePrefix", true,
                "chromecastEnabled", true
        ));
        res.put("Source", "Yolk");
        return res;
    }

    private static String extractBearer(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return h.substring(7).trim();
        }
        return null;
    }
}
