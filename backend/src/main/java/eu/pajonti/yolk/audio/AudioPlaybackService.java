package eu.pajonti.yolk.audio;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.PlaybackSessionsRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastEpisodesRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastsRecord;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Unified Audio Playback & Cross-Device Progress Engine (REQ-09-01, REQ-09-02, REQ-09-03):
 * - Starts Direct Play or dynamic FFmpeg HLS PlaybackSessions for Audiobooks & Podcast Episodes
 * - Resolves multi-track folders cleanly while keeping paths confined to library roots
 * - Periodic sync with 20s initial anti-overwrite protection, persisting user_file_progress /
 *   user_work_progress / user_episode_progress / consumption_sessions
 * - Broadcasts WS AUDIO_PROGRESS_SYNC across all devices of the user
 * - Offline session reconciliation (sync-local) by updated_at timestamp
 * - Audio bookmarks stored in the unified notebook_entries table (anchor_type = AUDIO_MS)
 */
@Service
public class AudioPlaybackService {

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ReaderFileResolver fileResolver;
    private final CatalogSecurityScope securityScope;
    private final HlsStreamManager hlsStreamManager;
    private final RealtimeEventBus eventBus;
    private final ObjectMapper objectMapper;

    public AudioPlaybackService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ReaderFileResolver fileResolver,
            CatalogSecurityScope securityScope,
            HlsStreamManager hlsStreamManager,
            RealtimeEventBus eventBus,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.fileResolver = fileResolver;
        this.securityScope = securityScope;
        this.hlsStreamManager = hlsStreamManager;
        this.eventBus = eventBus;
        this.objectMapper = objectMapper;
    }

    public record PlayRequest(
            String deviceId,
            String deviceName,
            String deviceOs,
            String clientName,
            List<String> supportedMimeTypes,
            boolean forceDirectPlay,
            boolean forceTranscode,
            Double startTimeSeconds
    ) {}

    public record AudioTrackView(
            int index,
            String fileName,
            double startOffset,
            double duration,
            String mimeType,
            String streamUrl
    ) {}

    public record AudioChapterView(
            int id,
            double start,
            double end,
            String title,
            boolean locked
    ) {}

    public record AudioBookmarkView(
            String id,
            String workId,
            double timeSeconds,
            String title,
            String noteContent,
            String color,
            String chapterTitle,
            String createdAt
    ) {}

    public record PlaybackSessionView(
            String sessionId,
            String itemType,
            String workId,
            String podcastId,
            String podcastEpisodeId,
            String mediaFileId,
            String title,
            String author,
            String coverUrl,
            String playMethod,
            String negotiationReason,
            String hlsPlaylistUrl,
            double currentTimeSeconds,
            double durationSeconds,
            List<AudioTrackView> tracks,
            List<AudioChapterView> chapters,
            List<AudioBookmarkView> bookmarks
    ) {}

    public record SyncProgressRequest(
            double currentTimeSeconds,
            double timeListenedSeconds,
            Double durationSeconds,
            Integer trackIndex,
            Boolean forceOverwrite
    ) {}

    public record OfflineSessionItem(
            String itemType,
            String workId,
            String podcastEpisodeId,
            String mediaFileId,
            double currentTimeSeconds,
            double durationSeconds,
            double timeListenedSeconds,
            String updatedAt,
            String deviceName
    ) {}

    public record CreateBookmarkRequest(
            double timeSeconds,
            String title,
            String noteContent,
            String color,
            String chapterTitle
    ) {}

    @Transactional
    public PlaybackSessionView startWorkPlayback(YolkPrincipal principal, String workId, PlayRequest req) {
        if (!principal.has(Permission.CAN_LISTEN) && !principal.has(Permission.CAN_READ)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_LISTEN permission");
        }
        fileResolver.assertWorkVisible(principal, workId);

        MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .limit(1)
                .fetchOne();
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No audiobook media file attached to this work");
        }

        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForListen(principal, mf.getId());
        List<ResolvedTrack> resolvedTracks = resolveAudiobookTracks(resolved);
        List<Path> diskTracks = resolvedTracks.stream().map(ResolvedTrack::path).toList();

        double totalDuration = resolved.file().getDurationSeconds() != null && resolved.file().getDurationSeconds() > 0
                ? resolved.file().getDurationSeconds()
                : resolvedTracks.stream().mapToDouble(ResolvedTrack::duration).sum();

        // Fetch saved progress
        var fileProg = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                .fetchOne();
        double savedPos = (req != null && req.startTimeSeconds() != null)
                ? Math.max(0.0, req.startTimeSeconds())
                : (fileProg != null && fileProg.getCurrentTimeSeconds() != null ? fileProg.getCurrentTimeSeconds() : 0.0);

        AudioCapabilityNegotiator.NegotiationDecision decision = AudioCapabilityNegotiator.negotiate(
                mf.getFileType(),
                mf.getCodec(),
                req == null ? null : req.supportedMimeTypes(),
                req != null && req.forceDirectPlay(),
                req != null && req.forceTranscode()
        );

        String sessionId = UUID.randomUUID().toString();
        String hlsUrl = null;
        if ("HLS".equals(decision.playMethod())) {
            hlsStreamManager.startStream(sessionId, principal.userId(), diskTracks, decision.canStreamCopyInHls(), savedPos);
            hlsUrl = "/api/v1/audio/hls/" + sessionId + "/playlist.m3u8";
        }

        String now = Instant.now().toString();
        writeDsl.insertInto(PlaybackSessions.PLAYBACK_SESSIONS)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.ID, sessionId)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID, principal.userId())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.ITEM_TYPE, "WORK")
                .set(PlaybackSessions.PLAYBACK_SESSIONS.WORK_ID, workId)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.MEDIA_FILE_ID, mf.getId())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.PLAY_METHOD, decision.playMethod())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DEVICE_ID, req == null ? null : req.deviceId())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DEVICE_NAME, req == null || req.deviceName() == null ? "Yolk Web" : req.deviceName())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DEVICE_OS, req == null ? null : req.deviceOs())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.CLIENT_NAME, req == null || req.clientName() == null ? "Yolk Web" : req.clientName())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.CURRENT_TIME_SECONDS, savedPos)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DURATION_SECONDS, totalDuration)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.START_TIME_SECONDS, savedPos)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.TIME_LISTENING_SECONDS, 0.0)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.HLS_OFFSET_SECONDS, "HLS".equals(decision.playMethod()) ? savedPos : 0.0)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.IS_ACTIVE, 1)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.STARTED_AT, now)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.UPDATED_AT, now)
                .execute();

        String mime = AudioCapabilityNegotiator.mimeTypeForFormat(mf.getFileType());
        List<AudioTrackView> trackViews = new ArrayList<>();
        for (int i = 0; i < resolvedTracks.size(); i++) {
            ResolvedTrack rt = resolvedTracks.get(i);
            String streamUrl = resolvedTracks.size() == 1
                    ? "/api/v1/audio/stream/" + mf.getId()
                    : "/api/v1/audio/stream/" + mf.getId() + "/track/" + i;
            trackViews.add(new AudioTrackView(i, rt.fileName(), rt.startOffset(), rt.duration(), mime, streamUrl));
        }

        List<AudioChapterView> chapters = parseChapters(mf.getChaptersJson());
        List<AudioBookmarkView> bookmarks = listBookmarks(principal.userId(), workId);
        String author = resolved.work().getFtsAuthorsText();

        return new PlaybackSessionView(
                sessionId, "WORK", workId, null, null, mf.getId(),
                resolved.work().getTitle(), author,
                "/api/v1/covers/" + workId + "?slot=audio",
                decision.playMethod(), decision.reason(), hlsUrl,
                savedPos, totalDuration, trackViews, chapters, bookmarks
        );
    }

    @Transactional
    public PlaybackSessionView startEpisodePlayback(YolkPrincipal principal, String episodeId, PlayRequest req) {
        if (!principal.has(Permission.CAN_LISTEN) && !principal.has(Permission.CAN_READ)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_LISTEN permission");
        }
        PodcastEpisodesRecord ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(episodeId))
                .fetchOne();
        if (ep == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast episode not found");

        PodcastsRecord pod = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(Podcasts.PODCASTS.ID.eq(ep.getPodcastId()))
                .fetchOne();
        if (pod == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast not found");

        var epProg = readDsl.selectFrom(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID.eq(episodeId))
                .fetchOne();
        double savedPos = (req != null && req.startTimeSeconds() != null)
                ? Math.max(0.0, req.startTimeSeconds())
                : (epProg != null ? epProg.getCurrentTimeSeconds() : 0.0);

        String sessionId = UUID.randomUUID().toString();
        boolean hasLocal = ep.getIsDownloaded() == 1 && ep.getFilePath() != null && Files.isRegularFile(Path.of(ep.getFilePath()));
        String streamUrl = hasLocal ? "/api/v1/audio/episodes/" + episodeId + "/stream" : ep.getEnclosureUrl();
        String playMethod = "DIRECT";
        String hlsUrl = null;
        if (hasLocal && req != null && req.forceTranscode()) {
            hlsStreamManager.startStream(sessionId, principal.userId(), List.of(Path.of(ep.getFilePath())), true, savedPos);
            playMethod = "HLS";
            hlsUrl = "/api/v1/audio/hls/" + sessionId + "/playlist.m3u8";
        }

        String now = Instant.now().toString();
        double dur = ep.getDurationSeconds() == null ? 0.0 : ep.getDurationSeconds();
        writeDsl.insertInto(PlaybackSessions.PLAYBACK_SESSIONS)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.ID, sessionId)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID, principal.userId())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.ITEM_TYPE, "PODCAST_EPISODE")
                .set(PlaybackSessions.PLAYBACK_SESSIONS.PODCAST_EPISODE_ID, episodeId)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.PLAY_METHOD, playMethod)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DEVICE_ID, req == null ? null : req.deviceId())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DEVICE_NAME, req == null || req.deviceName() == null ? "Yolk Web" : req.deviceName())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.CLIENT_NAME, req == null || req.clientName() == null ? "Yolk Web" : req.clientName())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.CURRENT_TIME_SECONDS, savedPos)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DURATION_SECONDS, dur)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.START_TIME_SECONDS, savedPos)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.TIME_LISTENING_SECONDS, 0.0)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.IS_ACTIVE, 1)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.STARTED_AT, now)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.UPDATED_AT, now)
                .execute();

        AudioTrackView track = new AudioTrackView(0, ep.getTitle(), 0.0, dur,
                ep.getEnclosureType() != null ? ep.getEnclosureType() : "audio/mpeg", streamUrl);
        return new PlaybackSessionView(
                sessionId, "PODCAST_EPISODE", null, pod.getId(), episodeId, null,
                ep.getTitle(), pod.getTitle(),
                "/api/v1/podcasts/" + pod.getId() + "/cover",
                playMethod, "Podcast playback", hlsUrl,
                savedPos, dur, List.of(track), parseChapters(ep.getChaptersJson()), List.of()
        );
    }

    /**
     * Synchronizes active playback session progress with 20s anti-overwrite threshold and
     * broadcasts WS AUDIO_PROGRESS_SYNC to all user sessions for cross-device silent seek / conflict alert.
     */
    @Transactional
    public Map<String, Object> syncSession(YolkPrincipal principal, String sessionId, SyncProgressRequest req) {
        PlaybackSessionsRecord sess = writeDsl.selectFrom(PlaybackSessions.PLAYBACK_SESSIONS)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.ID.eq(sessionId))
                .and(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (sess == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Playback session not found");

        double curTime = Math.max(0.0, req.currentTimeSeconds());
        double duration = (req.durationSeconds() != null && req.durationSeconds() > 0)
                ? req.durationSeconds()
                : (sess.getDurationSeconds() != null ? sess.getDurationSeconds() : 0.0);
        double listened = Math.max(0.0, req.timeListenedSeconds());
        double totalListened = (sess.getTimeListeningSeconds() == null ? 0.0 : sess.getTimeListeningSeconds()) + listened;
        double pct = duration > 0 ? Math.min(100.0, (curTime / duration) * 100.0) : 0.0;
        String now = Instant.now().toString();

        // Anti-overwrite guard: refuse resetting a saved > 20s position back to < 5s on initial load unless forceOverwrite
        boolean shouldPersistPosition = true;
        if (!Boolean.TRUE.equals(req.forceOverwrite()) && curTime < 5.0 && sess.getStartTimeSeconds() > 20.0 && totalListened < 15.0) {
            shouldPersistPosition = false;
        }

        writeDsl.update(PlaybackSessions.PLAYBACK_SESSIONS)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.CURRENT_TIME_SECONDS, shouldPersistPosition ? curTime : sess.getCurrentTimeSeconds())
                .set(PlaybackSessions.PLAYBACK_SESSIONS.DURATION_SECONDS, duration)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.TIME_LISTENING_SECONDS, totalListened)
                .set(PlaybackSessions.PLAYBACK_SESSIONS.UPDATED_AT, now)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.ID.eq(sessionId))
                .execute();

        if (shouldPersistPosition) {
            if ("WORK".equals(sess.getItemType()) && sess.getWorkId() != null) {
                persistWorkAudioProgress(principal.userId(), sess.getWorkId(), sess.getMediaFileId(),
                        curTime, duration, pct, req.trackIndex(), sess.getDeviceName(), now);
            } else if ("PODCAST_EPISODE".equals(sess.getItemType()) && sess.getPodcastEpisodeId() != null) {
                persistEpisodeProgress(principal.userId(), sess.getPodcastEpisodeId(), curTime, duration, pct, now);
            }
            // Broadcast cross-device sync over WebSocket
            eventBus.sendToUser(principal.userId(), "AUDIO_PROGRESS_SYNC", Map.of(
                    "sessionId", sessionId,
                    "itemType", sess.getItemType(),
                    "workId", sess.getWorkId() == null ? "" : sess.getWorkId(),
                    "podcastEpisodeId", sess.getPodcastEpisodeId() == null ? "" : sess.getPodcastEpisodeId(),
                    "currentTimeSeconds", curTime,
                    "progressPercent", pct,
                    "deviceName", sess.getDeviceName() == null ? "" : sess.getDeviceName(),
                    "updatedAt", now
            ));
        }

        return Map.of("sessionId", sessionId, "persisted", shouldPersistPosition, "currentTimeSeconds", curTime, "progressPercent", pct);
    }

    @Transactional
    public void closeSession(YolkPrincipal principal, String sessionId, SyncProgressRequest finalSync) {
        if (finalSync != null) {
            syncSession(principal, sessionId, finalSync);
        }
        PlaybackSessionsRecord sess = writeDsl.selectFrom(PlaybackSessions.PLAYBACK_SESSIONS)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.ID.eq(sessionId))
                .and(PlaybackSessions.PLAYBACK_SESSIONS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (sess != null) {
            String now = Instant.now().toString();
            writeDsl.update(PlaybackSessions.PLAYBACK_SESSIONS)
                    .set(PlaybackSessions.PLAYBACK_SESSIONS.IS_ACTIVE, 0)
                    .set(PlaybackSessions.PLAYBACK_SESSIONS.UPDATED_AT, now)
                    .where(PlaybackSessions.PLAYBACK_SESSIONS.ID.eq(sessionId))
                    .execute();

            int durInt = (int) Math.round(sess.getTimeListeningSeconds() == null ? 0.0 : sess.getTimeListeningSeconds());
            if (durInt >= 5) {
                LocalDate today = LocalDate.now(ZoneOffset.UTC);
                writeDsl.insertInto(ConsumptionSessions.CONSUMPTION_SESSIONS)
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ID, UUID.randomUUID().toString())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.USER_ID, principal.userId())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_TYPE, sess.getItemType())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_ID,
                                "WORK".equals(sess.getItemType()) ? sess.getWorkId() : sess.getPodcastEpisodeId())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.MEDIA_TYPE,
                                "WORK".equals(sess.getItemType()) ? "AUDIOBOOK" : "PODCAST")
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DEVICE_ID, sess.getDeviceId())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PLAY_METHOD, sess.getPlayMethod())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.START_TIME, sess.getStartedAt())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.END_TIME, now)
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DURATION_SECONDS, durInt)
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.START_POSITION, String.valueOf(sess.getStartTimeSeconds()))
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.END_POSITION, String.valueOf(sess.getCurrentTimeSeconds()))
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PROGRESS_DELTA,
                                Math.max(0.0, sess.getCurrentTimeSeconds() - sess.getStartTimeSeconds()))
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DATE_YMD, today.toString())
                        .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DAY_OF_WEEK, today.getDayOfWeek().getValue())
                        .execute();
            }
        }
        hlsStreamManager.stopStream(sessionId);
    }

    /**
     * Offline mobile/PWA session reconciliation: accepts a batch of local sessions and applies
     * only those with a newer updatedAt timestamp than what is already stored in SQLite.
     */
    @Transactional
    public Map<String, Integer> syncLocalOfflineSessions(YolkPrincipal principal, List<OfflineSessionItem> items) {
        if (items == null || items.isEmpty()) return Map.of("synced", 0, "skippedStale", 0);
        int synced = 0;
        int skipped = 0;
        for (OfflineSessionItem item : items) {
            String ts = (item.updatedAt() == null || item.updatedAt().isBlank()) ? Instant.now().toString() : item.updatedAt();
            double pct = item.durationSeconds() > 0 ? Math.min(100.0, (item.currentTimeSeconds() / item.durationSeconds()) * 100.0) : 0.0;
            if ("PODCAST_EPISODE".equalsIgnoreCase(item.itemType()) && item.podcastEpisodeId() != null) {
                String existingTs = writeDsl.select(UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT)
                        .from(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                        .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(principal.userId()))
                        .and(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID.eq(item.podcastEpisodeId()))
                        .fetchOneInto(String.class);
                if (existingTs != null && existingTs.compareTo(ts) >= 0) {
                    skipped++;
                    continue;
                }
                persistEpisodeProgress(principal.userId(), item.podcastEpisodeId(), item.currentTimeSeconds(), item.durationSeconds(), pct, ts);
                synced++;
            } else if (item.workId() != null) {
                String existingTs = writeDsl.select(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT)
                        .from(UserWorkProgress.USER_WORK_PROGRESS)
                        .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                        .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(item.workId()))
                        .fetchOneInto(String.class);
                if (existingTs != null && existingTs.compareTo(ts) >= 0) {
                    skipped++;
                    continue;
                }
                String mfId = item.mediaFileId();
                if (mfId == null) {
                    mfId = writeDsl.select(MediaFiles.MEDIA_FILES.ID)
                            .from(MediaFiles.MEDIA_FILES)
                            .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(item.workId()))
                            .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                            .limit(1)
                            .fetchOneInto(String.class);
                }
                persistWorkAudioProgress(principal.userId(), item.workId(), mfId,
                        item.currentTimeSeconds(), item.durationSeconds(), pct, 0,
                        item.deviceName() != null ? item.deviceName() : "Offline", ts);
                synced++;
            }
        }
        return Map.of("synced", synced, "skippedStale", skipped);
    }

    public List<AudioBookmarkView> listBookmarks(String userId, String workId) {
        return readDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(userId))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(workId))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE.eq("AUDIO_MS"))
                .orderBy(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT.desc())
                .fetch(r -> {
                    double sec = 0.0;
                    try { sec = Long.parseLong(r.getAnchorValue()) / 1000.0; } catch (Exception ignored) {}
                    return new AudioBookmarkView(r.getId(), r.getWorkId(), sec, r.getTitle(),
                            r.getNoteContent(), r.getColor(), r.getChapterTitle(), r.getCreatedAt());
                });
    }

    @Transactional
    public AudioBookmarkView createBookmark(YolkPrincipal principal, String workId, CreateBookmarkRequest req) {
        fileResolver.assertWorkVisible(principal, workId);
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        long ms = Math.max(0L, Math.round(req.timeSeconds() * 1000.0));
        String mfId = readDsl.select(MediaFiles.MEDIA_FILES.ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                .limit(1)
                .fetchOneInto(String.class);
        writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, id)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, principal.userId())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, workId)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.MEDIA_FILE_ID, mfId)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, "BOOKMARK")
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, "AUDIO_MS")
                .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, String.valueOf(ms))
                .set(NotebookEntries.NOTEBOOK_ENTRIES.TITLE, req.title() == null || req.title().isBlank() ? "Signet audio" : req.title().trim())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, req.noteContent())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.COLOR, req.color() == null || req.color().isBlank() ? "amber" : req.color())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE, req.chapterTitle())
                .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                .execute();
        return new AudioBookmarkView(id, workId, ms / 1000.0, req.title(), req.noteContent(),
                req.color() == null ? "amber" : req.color(), req.chapterTitle(), now);
    }

    @Transactional
    public void deleteBookmark(YolkPrincipal principal, String bookmarkId) {
        writeDsl.deleteFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(bookmarkId))
                .and(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId()))
                .execute();
    }

    public record ResolvedTrack(int index, String fileName, Path path, double startOffset, double duration) {}

    public List<ResolvedTrack> resolveAudiobookTracks(ReaderFileResolver.ResolvedMediaFile resolved) {
        Path primary = resolved.diskPath();
        Path folder = Files.isDirectory(primary) ? primary : primary.getParent();
        List<ResolvedTrack> out = new ArrayList<>();
        try {
            List<Map<String, Object>> parsed = objectMapper.readValue(
                    resolved.file().getAudioTracksJson(), new TypeReference<>() {});
            if (parsed != null && !parsed.isEmpty()) {
                for (int i = 0; i < parsed.size(); i++) {
                    Map<String, Object> m = parsed.get(i);
                    String fname = String.valueOf(m.getOrDefault("fileName", primary.getFileName().toString()));
                    Path candidate = folder.resolve(fname).normalize();
                    if (!candidate.startsWith(folder) || !Files.isRegularFile(candidate)) {
                        if (i == 0 && Files.isRegularFile(primary)) candidate = primary;
                        else continue;
                    }
                    double start = m.get("startOffset") instanceof Number n ? n.doubleValue() : 0.0;
                    double dur = m.get("duration") instanceof Number n ? n.doubleValue() : 0.0;
                    out.add(new ResolvedTrack(i, candidate.getFileName().toString(), candidate, start, dur));
                }
            }
        } catch (Exception ignored) {}

        if (out.isEmpty() && Files.isDirectory(primary)) {
            try (var stream = Files.list(primary)) {
                List<Path> files = stream.filter(Files::isRegularFile).sorted().toList();
                for (int i = 0; i < files.size(); i++) {
                    Path f = files.get(i);
                    out.add(new ResolvedTrack(i, f.getFileName().toString(), f, 0.0, 0.0));
                }
            } catch (Exception ignored) {}
        }

        if (out.isEmpty()) {
            double dur = resolved.file().getDurationSeconds() == null ? 0.0 : resolved.file().getDurationSeconds();
            out.add(new ResolvedTrack(0, primary.getFileName().toString(), primary, 0.0, dur));
        }
        return out;
    }

    public void persistWorkAudioProgress(
            String userId, String workId, String mediaFileId,
            double curTime, double duration, double pct, Integer trackIndex, String deviceName, String now
    ) {
        boolean finished = pct >= 98.5 || (duration > 60 && (duration - curTime) <= 15.0);
        if (mediaFileId != null) {
            writeDsl.insertInto(UserFileProgress.USER_FILE_PROGRESS)
                    .set(UserFileProgress.USER_FILE_PROGRESS.USER_ID, userId)
                    .set(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID, mediaFileId)
                    .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, workId)
                    .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, String.format(Locale.ROOT, "%.2f", curTime))
                    .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, pct)
                    .set(UserFileProgress.USER_FILE_PROGRESS.CURRENT_TIME_SECONDS, curTime)
                    .set(UserFileProgress.USER_FILE_PROGRESS.DURATION_SECONDS, duration)
                    .set(UserFileProgress.USER_FILE_PROGRESS.TRACK_INDEX, trackIndex == null ? 0 : trackIndex)
                    .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, "AUDIO")
                    .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, deviceName)
                    .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                    .onConflict(UserFileProgress.USER_FILE_PROGRESS.USER_ID, UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID)
                    .doUpdate()
                    .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, String.format(Locale.ROOT, "%.2f", curTime))
                    .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, pct)
                    .set(UserFileProgress.USER_FILE_PROGRESS.CURRENT_TIME_SECONDS, curTime)
                    .set(UserFileProgress.USER_FILE_PROGRESS.DURATION_SECONDS, duration)
                    .set(UserFileProgress.USER_FILE_PROGRESS.TRACK_INDEX, trackIndex == null ? 0 : trackIndex)
                    .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, deviceName)
                    .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                    .execute();
        }
        String status = finished ? "READ" : (pct > 0.5 ? "READING" : "UNREAD");
        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, userId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_STARTED, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, finished ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .doUpdate()
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, finished ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
    }

    public void persistEpisodeProgress(String userId, String episodeId, double curTime, double duration, double pct, String now) {
        boolean finished = pct >= 98.0 || (duration > 60 && (duration - curTime) <= 15.0);
        writeDsl.insertInto(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID, userId)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID, episodeId)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.CURRENT_TIME_SECONDS, curTime)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.DURATION_SECONDS, duration)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.IS_FINISHED, finished ? 1 : 0)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.FINISHED_AT, finished ? now : null)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT, now)
                .onConflict(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID, UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID)
                .doUpdate()
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.CURRENT_TIME_SECONDS, curTime)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.DURATION_SECONDS, duration)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.IS_FINISHED, finished ? 1 : 0)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.FINISHED_AT, finished ? now : null)
                .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT, now)
                .execute();
    }

    public List<AudioChapterView> parseChapters(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(json, new TypeReference<>() {});
            List<AudioChapterView> out = new ArrayList<>();
            for (int i = 0; i < raw.size(); i++) {
                Map<String, Object> m = raw.get(i);
                int id = m.get("id") instanceof Number n ? n.intValue() : i;
                double start = m.get("start") instanceof Number n ? n.doubleValue() : 0.0;
                double end = m.get("end") instanceof Number n ? n.doubleValue() : start;
                String title = String.valueOf(m.getOrDefault("title", "Chapter " + (i + 1)));
                boolean locked = Boolean.TRUE.equals(m.get("locked"));
                out.add(new AudioChapterView(id, start, end, title, locked));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }
}
