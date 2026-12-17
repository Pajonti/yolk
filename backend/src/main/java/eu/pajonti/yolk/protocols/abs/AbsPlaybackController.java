package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.audio.HlsStreamManager;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * Audiobookshelf-compatible playback session, progress sync, offline local sync, bookmark and HLS segment controller under /abs.
 */
@RestController
@RequestMapping("/abs")
@Hidden
public class AbsPlaybackController {

    private final AudioPlaybackService playbackService;
    private final HlsStreamManager hlsStreamManager;
    private final ReaderFileResolver fileResolver;
    private final DSLContext readDsl;
    private final DSLContext writeDsl;

    public AbsPlaybackController(
            AudioPlaybackService playbackService,
            HlsStreamManager hlsStreamManager,
            ReaderFileResolver fileResolver,
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl
    ) {
        this.playbackService = playbackService;
        this.hlsStreamManager = hlsStreamManager;
        this.fileResolver = fileResolver;
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
    }

    public record AbsDeviceInfo(String deviceId, String clientName, String clientVersion, String osName) {}

    public record AbsPlayRequest(
            AbsDeviceInfo deviceInfo,
            List<String> supportedMimeTypes,
            boolean forceDirectPlay,
            boolean forceTranscode,
            String mediaPlayer
    ) {}

    public record AbsSyncBody(Double currentTime, Double timeListened, Double duration) {}

    public record AbsProgressPatch(Double currentTime, Double duration, Double progress, Boolean isFinished) {}

    public record AbsBookmarkBody(double time, String title) {}

    @PostMapping("/api/items/{itemId}/play")
    public Map<String, Object> playWork(
            @PathVariable String itemId,
            @RequestBody(required = false) AbsPlayRequest body,
            HttpServletRequest req
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        String rawToken = (String) req.getAttribute(AbsAuthController.ATTR_ABS_RAW_TOKEN);
        var playReq = toYolkPlayRequest(body);
        AudioPlaybackService.PlaybackSessionView sess = playbackService.startWorkPlayback(p, itemId, playReq);
        return toAbsSessionResponse(p, sess, itemId, null, rawToken);
    }

    @PostMapping("/api/items/{itemId}/play/{episodeId}")
    public Map<String, Object> playEpisode(
            @PathVariable String itemId,
            @PathVariable String episodeId,
            @RequestBody(required = false) AbsPlayRequest body,
            HttpServletRequest req
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        String rawToken = (String) req.getAttribute(AbsAuthController.ATTR_ABS_RAW_TOKEN);
        var playReq = toYolkPlayRequest(body);
        AudioPlaybackService.PlaybackSessionView sess = playbackService.startEpisodePlayback(p, episodeId, playReq);
        return toAbsSessionResponse(p, sess, itemId, episodeId, rawToken);
    }

    @PostMapping("/api/session/{sessionId}/sync")
    public ResponseEntity<Map<String, Object>> syncSession(
            @PathVariable String sessionId,
            @RequestBody AbsSyncBody body
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        var res = playbackService.syncSession(p, sessionId, new AudioPlaybackService.SyncProgressRequest(
                body != null && body.currentTime() != null ? body.currentTime() : 0.0,
                body != null && body.timeListened() != null ? body.timeListened() : 0.0,
                body != null ? body.duration() : null,
                null,
                true
        ));
        return ResponseEntity.ok(res);
    }

    @PostMapping("/api/session/{sessionId}/close")
    public ResponseEntity<Void> closeSession(
            @PathVariable String sessionId,
            @RequestBody(required = false) AbsSyncBody body
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        AudioPlaybackService.SyncProgressRequest finalSync = (body != null && body.currentTime() != null)
                ? new AudioPlaybackService.SyncProgressRequest(
                        body.currentTime(),
                        body.timeListened() == null ? 0.0 : body.timeListened(),
                        body.duration(), null, true)
                : null;
        playbackService.closeSession(p, sessionId, finalSync);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/api/session/local")
    public Map<String, Integer> syncLocalSingle(@RequestBody Map<String, Object> body) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        return playbackService.syncLocalOfflineSessions(p, List.of(toOfflineItem(body)));
    }

    @PostMapping("/api/session/local-all")
    @SuppressWarnings("unchecked")
    public Map<String, Object> syncLocalAll(@RequestBody Map<String, Object> body) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        Object rawList = body != null ? body.get("sessions") : null;
        List<AudioPlaybackService.OfflineSessionItem> items = new ArrayList<>();
        if (rawList instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    items.add(toOfflineItem((Map<String, Object>) m));
                }
            }
        }
        Map<String, Integer> res = playbackService.syncLocalOfflineSessions(p, items);
        return Map.of("results", List.of(res));
    }

    @GetMapping({"/api/me/progress/{itemId}", "/api/me/progress/{itemId}/{episodeId}"})
    public Map<String, Object> getProgress(
            @PathVariable String itemId,
            @PathVariable(required = false) String episodeId
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        if (episodeId != null) {
            var ep = readDsl.selectFrom(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                    .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(p.userId()))
                    .and(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID.eq(episodeId))
                    .fetchOne();
            if (ep == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No episode progress");
            return Map.of(
                    "id", itemId + "-" + episodeId,
                    "libraryItemId", itemId,
                    "episodeId", episodeId,
                    "currentTime", ep.getCurrentTimeSeconds(),
                    "duration", ep.getDurationSeconds(),
                    "progress", ep.getProgressPercent() / 100.0,
                    "isFinished", ep.getIsFinished() == 1,
                    "lastUpdate", AbsTokenService.parseEpochMs(ep.getUpdatedAt())
            );
        }
        var fp = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(p.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.WORK_ID.eq(itemId))
                .and(UserFileProgress.USER_FILE_PROGRESS.SOURCE.eq("AUDIO"))
                .limit(1).fetchOne();
        if (fp == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No progress");
        double pct = fp.getProgressPercent() == null ? 0.0 : fp.getProgressPercent();
        return Map.of(
                "id", itemId,
                "libraryItemId", itemId,
                "currentTime", fp.getCurrentTimeSeconds() == null ? 0.0 : fp.getCurrentTimeSeconds(),
                "duration", fp.getDurationSeconds() == null ? 0.0 : fp.getDurationSeconds(),
                "progress", pct / 100.0,
                "isFinished", pct >= 98.5,
                "lastUpdate", AbsTokenService.parseEpochMs(fp.getUpdatedAt())
        );
    }

    @PatchMapping({"/api/me/progress/{itemId}", "/api/me/progress/{itemId}/{episodeId}"})
    public ResponseEntity<Void> patchProgress(
            @PathVariable String itemId,
            @PathVariable(required = false) String episodeId,
            @RequestBody AbsProgressPatch body
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        String now = Instant.now().toString();
        double cur = body.currentTime() == null ? 0.0 : body.currentTime();
        double dur = body.duration() == null ? 0.0 : body.duration();
        double pct = Boolean.TRUE.equals(body.isFinished()) ? 100.0
                : (body.progress() != null ? body.progress() * 100.0 : (dur > 0 ? Math.min(100.0, (cur / dur) * 100.0) : 0.0));

        if (episodeId != null) {
            playbackService.persistEpisodeProgress(p.userId(), episodeId, cur, dur, pct, now);
        } else {
            fileResolver.assertWorkVisible(p, itemId);
            String mfId = readDsl.select(MediaFiles.MEDIA_FILES.ID)
                    .from(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(itemId))
                    .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                    .limit(1).fetchOneInto(String.class);
            playbackService.persistWorkAudioProgress(p.userId(), itemId, mfId, cur, dur, pct, 0, "ABS Client", now);
        }
        return ResponseEntity.ok().build();
    }

    @PostMapping("/api/me/item/{itemId}/bookmark")
    public Map<String, Object> createBookmark(@PathVariable String itemId, @RequestBody AbsBookmarkBody body) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        var bm = playbackService.createBookmark(p, itemId, new AudioPlaybackService.CreateBookmarkRequest(
                body.time(), body.title(), null, "amber", null
        ));
        return Map.of(
                "libraryItemId", bm.workId(),
                "time", bm.timeSeconds(),
                "title", bm.title(),
                "createdAt", AbsTokenService.parseEpochMs(bm.createdAt())
        );
    }

    @DeleteMapping("/api/me/item/{itemId}/bookmark/{time}")
    public ResponseEntity<Void> deleteBookmarkByTime(@PathVariable String itemId, @PathVariable double time) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        long targetMs = Math.round(time * 1000.0);
        writeDsl.deleteFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(p.userId()))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(itemId))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE.eq("AUDIO_MS"))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE.eq(String.valueOf(targetMs)))
                .execute();
        return ResponseEntity.ok().build();
    }

    @GetMapping("/hls/{sessionId}/{fileName}")
    public ResponseEntity<Resource> serveAbsHls(
            @PathVariable String sessionId,
            @PathVariable String fileName
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        if (!hlsStreamManager.isOwnedBy(sessionId, p.userId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "HLS session not found");
        }
        Path file = hlsStreamManager.resolveHlsAsset(sessionId, fileName);
        if (file == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "HLS asset not ready");
        }
        MediaType mt = fileName.endsWith(".m3u8")
                ? MediaType.parseMediaType("application/vnd.apple.mpegurl")
                : MediaType.parseMediaType("video/mp2t");
        return ResponseEntity.ok()
                .contentType(mt)
                .cacheControl(CacheControl.noCache())
                .body(new FileSystemResource(file));
    }

    // ---- Mapping Helpers ----

    private AudioPlaybackService.PlayRequest toYolkPlayRequest(AbsPlayRequest body) {
        if (body == null) {
            return new AudioPlaybackService.PlayRequest(null, "ABS Client", null, "ABS Client", null, false, false, null);
        }
        return new AudioPlaybackService.PlayRequest(
                body.deviceInfo() != null ? body.deviceInfo().deviceId() : null,
                body.deviceInfo() != null && body.deviceInfo().clientName() != null ? body.deviceInfo().clientName() : "ABS Client",
                body.deviceInfo() != null ? body.deviceInfo().osName() : null,
                body.deviceInfo() != null && body.deviceInfo().clientName() != null ? body.deviceInfo().clientName() : "ABS Client",
                body.supportedMimeTypes(),
                body.forceDirectPlay(),
                body.forceTranscode(),
                null
        );
    }

    private Map<String, Object> toAbsSessionResponse(
            YolkPrincipal principal,
            AudioPlaybackService.PlaybackSessionView sess,
            String itemId,
            String episodeId,
            String rawToken
    ) {
        String q = rawToken != null && !rawToken.isBlank() ? "?token=" + rawToken : "";
        boolean isHls = "HLS".equals(sess.playMethod());
        List<Map<String, Object>> absTracks = new ArrayList<>();
        if (isHls) {
            absTracks.add(Map.of(
                    "index", 1,
                    "startOffset", 0.0,
                    "duration", sess.durationSeconds(),
                    "title", sess.title(),
                    "contentUrl", "/abs/hls/" + sess.sessionId() + "/playlist.m3u8" + q,
                    "mimeType", "application/vnd.apple.mpegurl"
            ));
        } else {
            for (var tr : sess.tracks()) {
                String ino = episodeId != null ? episodeId : String.valueOf(tr.index());
                absTracks.add(Map.of(
                        "index", tr.index() + 1,
                        "startOffset", tr.startOffset(),
                        "duration", tr.duration(),
                        "title", tr.fileName(),
                        "contentUrl", "/abs/api/items/" + itemId + "/file/" + ino + q,
                        "mimeType", tr.mimeType()
                ));
            }
        }

        List<Map<String, Object>> chapters = sess.chapters().stream()
                .map(c -> Map.<String, Object>of("id", c.id(), "start", c.start(), "end", c.end(), "title", c.title()))
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", sess.sessionId());
        out.put("userId", principal.userId());
        out.put("libraryItemId", itemId);
        out.put("episodeId", episodeId);
        out.put("mediaType", episodeId != null ? "podcast" : "book");
        out.put("displayTitle", sess.title());
        out.put("displayAuthor", sess.author() == null ? "" : sess.author());
        out.put("coverPath", "/abs/api/items/" + itemId + "/cover" + q);
        out.put("playMethod", isHls ? 3 : 0); // ABS enum: 0=DirectPlay, 3=Transcode(HLS)
        out.put("currentTime", sess.currentTimeSeconds());
        out.put("duration", sess.durationSeconds());
        out.put("startTime", sess.currentTimeSeconds());
        out.put("audioTracks", absTracks);
        out.put("chapters", chapters);
        out.put("serverVersion", "2.19.0");
        return out;
    }

    private AudioPlaybackService.OfflineSessionItem toOfflineItem(Map<String, Object> m) {
        String episodeId = m.get("episodeId") != null ? String.valueOf(m.get("episodeId")) : null;
        String itemId = m.get("libraryItemId") != null ? String.valueOf(m.get("libraryItemId")) : null;
        double cur = m.get("currentTime") instanceof Number n ? n.doubleValue() : 0.0;
        double dur = m.get("duration") instanceof Number n ? n.doubleValue() : 0.0;
        double listened = m.get("timeListening") instanceof Number n ? n.doubleValue() : 0.0;
        String updatedAt = Instant.now().toString();
        if (m.get("updatedAt") instanceof Number n) {
            updatedAt = Instant.ofEpochMilli(n.longValue()).toString();
        }
        return new AudioPlaybackService.OfflineSessionItem(
                episodeId != null && !episodeId.isBlank() ? "PODCAST_EPISODE" : "WORK",
                itemId, episodeId, null, cur, dur, listened, updatedAt, "ABS Offline"
        );
    }
}
