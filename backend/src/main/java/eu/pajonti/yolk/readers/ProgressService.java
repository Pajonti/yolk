package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.ConsumptionSessions;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.ReaderPreferences;
import eu.pajonti.yolk.jooq.tables.UserFileProgress;
import eu.pajonti.yolk.jooq.tables.UserHiddenSeries;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.ReaderPreferencesRecord;
import eu.pajonti.yolk.jooq.tables.records.UserFileProgressRecord;
import eu.pajonti.yolk.jooq.tables.records.UserWorkProgressRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 9-status reading progress tracker, per-file position sync, consumption session logger and
 * global/per-work reader preferences (REQ-08-01, REQ-08-02, REQ-09-01..03).
 */
@Service
public class ProgressService {

    public static final Set<String> VALID_STATUSES = Set.of(
            "UNREAD", "READING", "RE_READING", "READ", "PARTIALLY_READ", "PAUSED", "WONT_READ", "ABANDONED", "UNSET"
    );
    public static final Set<String> VALID_READER_KINDS = Set.of("EBOOK", "PDF", "COMIC", "AUDIO");

    public record FileProgressView(
            String mediaFileId,
            String positionData,
            String positionHref,
            double progressPercent,
            Double currentTimeSeconds,
            Double durationSeconds,
            Integer trackIndex,
            String source,
            String deviceName,
            String updatedAt
    ) {}

    public record WorkProgressView(
            String workId,
            String readStatus,
            boolean isArchived,
            boolean hideFromContinue,
            Double personalRating,
            double progressPercent,
            String dateStarted,
            String dateFinished,
            int timesStarted,
            String lastReadAt,
            List<FileProgressView> files
    ) {}

    public record UpdateWorkProgressInput(
            String readStatus,
            Boolean isArchived,
            Boolean hideFromContinue,
            Double personalRating,
            Double progressPercent,
            String dateStarted,
            String dateFinished,
            Boolean resetProgress
    ) {}

    public record UpdateFileProgressInput(
            String positionData,
            String positionHref,
            Double progressPercent,
            Double currentTimeSeconds,
            Double durationSeconds,
            Integer trackIndex,
            String source,
            String deviceName,
            Integer sessionDurationSeconds,
            String startPosition
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final ReaderFileResolver fileResolver;
    private final CatalogService catalogService;
    private final RealtimeEventBus realtimeEventBus;

    public ProgressService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            ReaderFileResolver fileResolver,
            CatalogService catalogService,
            RealtimeEventBus realtimeEventBus
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.fileResolver = fileResolver;
        this.catalogService = catalogService;
        this.realtimeEventBus = realtimeEventBus;
    }

    public WorkProgressView getWorkProgress(YolkPrincipal principal, String workId) {
        fileResolver.assertWorkVisible(principal, workId);
        return loadWorkProgressOn(readDsl, principal.userId(), workId);
    }

    @Transactional
    public WorkProgressView updateWorkProgress(YolkPrincipal principal, String workId, UpdateWorkProgressInput input) {
        fileResolver.assertWorkVisible(principal, workId);
        String now = Instant.now().toString();
        UserWorkProgressRecord existing = writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId())
                        .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId)))
                .fetchOne();

        String status = existing != null ? existing.getReadStatus() : "UNSET";
        boolean archived = existing != null && existing.getIsArchived() == 1;
        boolean hide = existing != null && existing.getHideFromContinue() == 1;
        Double rating = existing != null ? existing.getPersonalRating() : null;
        double pct = existing != null ? existing.getProgressPercent() : 0.0;
        String dateStarted = existing != null ? existing.getDateStarted() : null;
        String dateFinished = existing != null ? existing.getDateFinished() : null;
        int timesStarted = existing != null ? existing.getTimesStarted() : 0;
        String lastReadAt = existing != null ? existing.getLastReadAt() : null;
        String statusModifiedAt = existing != null ? existing.getStatusModifiedAt() : null;

        if (Boolean.TRUE.equals(input.resetProgress())) {
            status = "UNREAD";
            pct = 0.0;
            dateStarted = null;
            dateFinished = null;
            statusModifiedAt = now;
            writeDsl.deleteFrom(UserFileProgress.USER_FILE_PROGRESS)
                    .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId())
                            .and(UserFileProgress.USER_FILE_PROGRESS.WORK_ID.eq(workId)))
                    .execute();
        }
        if (input.readStatus() != null && !input.readStatus().isBlank()) {
            String candidate = input.readStatus().trim().toUpperCase(Locale.ROOT);
            if (!VALID_STATUSES.contains(candidate)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported readStatus: " + candidate);
            }
            if (!candidate.equals(status)) {
                statusModifiedAt = now;
                if (("READING".equals(candidate) || "RE_READING".equals(candidate)) && dateStarted == null) {
                    dateStarted = now;
                    timesStarted++;
                }
                if ("READ".equals(candidate)) {
                    if (dateStarted == null) dateStarted = now;
                    dateFinished = now;
                    pct = 100.0;
                }
            }
            status = candidate;
            lastReadAt = now;
        }
        if (input.isArchived() != null) archived = input.isArchived();
        if (input.hideFromContinue() != null) hide = input.hideFromContinue();
        if (input.personalRating() != null) {
            double r = input.personalRating();
            if (r == 0.0) {
                rating = null;
            } else {
                rating = Math.round(Math.clamp(r, 0.5, 5.0) * 2.0) / 2.0;
            }
        }
        if (input.progressPercent() != null) {
            pct = Math.clamp(input.progressPercent(), 0.0, 100.0);
        }
        if (input.dateStarted() != null) dateStarted = input.dateStarted().isBlank() ? null : input.dateStarted();
        if (input.dateFinished() != null) dateFinished = input.dateFinished().isBlank() ? null : input.dateFinished();

        upsertWorkProgressOn(writeDsl, principal.userId(), workId, status, archived, hide, rating, pct,
                dateStarted, dateFinished, timesStarted, lastReadAt, statusModifiedAt, now);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);

        WorkProgressView view = loadWorkProgressOn(writeDsl, principal.userId(), workId);
        realtimeEventBus.sendToUser(principal.userId(), "PROGRESS_UPDATED", Map.of(
                "workId", workId, "readStatus", view.readStatus(), "progressPercent", view.progressPercent()
        ));
        return view;
    }

    @Transactional
    public WorkProgressView updateFileProgress(YolkPrincipal principal, String fileId, UpdateFileProgressInput input) {
        var resolved = fileResolver.resolveForRead(principal, fileId);
        MediaFilesRecord mf = resolved.file();
        String workId = mf.getWorkId();
        String now = Instant.now().toString();

        UserFileProgressRecord prevFile = writeDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId())
                        .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(fileId)))
                .fetchOne();
        double prevPct = prevFile != null ? prevFile.getProgressPercent() : 0.0;
        double newPct = input.progressPercent() != null ? Math.clamp(input.progressPercent(), 0.0, 100.0) : prevPct;
        String source = (input.source() != null && !input.source().isBlank()) ? input.source().toUpperCase(Locale.ROOT) : "WEB";

        writeDsl.insertInto(UserFileProgress.USER_FILE_PROGRESS)
                .set(UserFileProgress.USER_FILE_PROGRESS.USER_ID, principal.userId())
                .set(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID, fileId)
                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, workId)
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, input.positionData())
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_HREF, input.positionHref())
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, newPct)
                .set(UserFileProgress.USER_FILE_PROGRESS.CURRENT_TIME_SECONDS, input.currentTimeSeconds())
                .set(UserFileProgress.USER_FILE_PROGRESS.DURATION_SECONDS, input.durationSeconds())
                .set(UserFileProgress.USER_FILE_PROGRESS.TRACK_INDEX, input.trackIndex())
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, source)
                .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, input.deviceName())
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .onConflict(UserFileProgress.USER_FILE_PROGRESS.USER_ID, UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID)
                .doUpdate()
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, input.positionData())
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_HREF, input.positionHref())
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, newPct)
                .set(UserFileProgress.USER_FILE_PROGRESS.CURRENT_TIME_SECONDS, input.currentTimeSeconds())
                .set(UserFileProgress.USER_FILE_PROGRESS.DURATION_SECONDS, input.durationSeconds())
                .set(UserFileProgress.USER_FILE_PROGRESS.TRACK_INDEX, input.trackIndex())
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, source)
                .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, input.deviceName())
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .execute();

        // Sync aggregate user_work_progress
        UserWorkProgressRecord existing = writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId())
                        .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId)))
                .fetchOne();

        String status = existing != null ? existing.getReadStatus() : "UNSET";
        boolean archived = existing != null && existing.getIsArchived() == 1;
        boolean hide = existing != null && existing.getHideFromContinue() == 1;
        Double rating = existing != null ? existing.getPersonalRating() : null;
        String dateStarted = existing != null ? existing.getDateStarted() : null;
        String dateFinished = existing != null ? existing.getDateFinished() : null;
        int timesStarted = existing != null ? existing.getTimesStarted() : 0;
        String statusModifiedAt = existing != null ? existing.getStatusModifiedAt() : null;

        if (newPct >= 98.0 && !"READ".equals(status)) {
            status = "READ";
            if (dateStarted == null) dateStarted = now;
            dateFinished = now;
            statusModifiedAt = now;
        } else if (newPct > 0.0 && ("UNSET".equals(status) || "UNREAD".equals(status))) {
            status = "READING";
            if (dateStarted == null) {
                dateStarted = now;
                timesStarted++;
            }
            statusModifiedAt = now;
        }

        upsertWorkProgressOn(writeDsl, principal.userId(), workId, status, archived, hide, rating, newPct,
                dateStarted, dateFinished, timesStarted, now, statusModifiedAt, now);

        // Log consumption session when meaningful duration elapsed
        if (input.sessionDurationSeconds() != null && input.sessionDurationSeconds() >= 5) {
            int dur = Math.min(input.sessionDurationSeconds(), 86400);
            Instant endTime = Instant.now();
            Instant startTime = endTime.minusSeconds(dur);
            LocalDate utcDate = endTime.atZone(ZoneOffset.UTC).toLocalDate();
            String mediaType = switch (mf.getFileType().toUpperCase(Locale.ROOT)) {
                case "PDF" -> "PDF";
                case "CBZ", "CBR", "CB7", "CBT" -> "COMIC";
                case "AUDIO", "M4B", "MP3", "FLAC", "OPUS" -> "AUDIOBOOK";
                default -> "EBOOK";
            };
            writeDsl.insertInto(ConsumptionSessions.CONSUMPTION_SESSIONS)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ID, UUID.randomUUID().toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.USER_ID, principal.userId())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_TYPE, "WORK")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_ID, workId)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.MEDIA_TYPE, mediaType)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DEVICE_ID, input.deviceName())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PLAY_METHOD, "WEB_READER")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.START_TIME, startTime.toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.END_TIME, endTime.toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DURATION_SECONDS, dur)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.START_POSITION, input.startPosition())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.END_POSITION, input.positionData())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PROGRESS_DELTA, Math.max(0.0, newPct - prevPct))
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DATE_YMD, utcDate.toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DAY_OF_WEEK, utcDate.getDayOfWeek().getValue())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.METADATA_SNAPSHOT_JSON, "{}")
                    .execute();
        }

        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        WorkProgressView view = loadWorkProgressOn(writeDsl, principal.userId(), workId);
        realtimeEventBus.sendToUser(principal.userId(), "PROGRESS_UPDATED", Map.of(
                "workId", workId, "fileId", fileId, "readStatus", view.readStatus(), "progressPercent", newPct
        ));
        return view;
    }

    public Map<String, Object> getReaderPreferences(YolkPrincipal principal, String readerKind, String workId) {
        String kind = normalizeReaderKind(readerKind);
        ReaderPreferencesRecord globalRec = readDsl.selectFrom(ReaderPreferences.READER_PREFERENCES)
                .where(ReaderPreferences.READER_PREFERENCES.USER_ID.eq(principal.userId())
                        .and(ReaderPreferences.READER_PREFERENCES.SCOPE_TYPE.eq("GLOBAL"))
                        .and(ReaderPreferences.READER_PREFERENCES.READER_KIND.eq(kind)))
                .fetchOne();
        ReaderPreferencesRecord workRec = (workId == null || workId.isBlank()) ? null : readDsl.selectFrom(ReaderPreferences.READER_PREFERENCES)
                .where(ReaderPreferences.READER_PREFERENCES.USER_ID.eq(principal.userId())
                        .and(ReaderPreferences.READER_PREFERENCES.SCOPE_TYPE.eq("WORK"))
                        .and(ReaderPreferences.READER_PREFERENCES.WORK_ID.eq(workId))
                        .and(ReaderPreferences.READER_PREFERENCES.READER_KIND.eq(kind)))
                .fetchOne();

        return Map.of(
                "readerKind", kind,
                "globalPrefsJson", globalRec != null ? globalRec.getPrefsJson() : "{}",
                "workPrefsJson", workRec != null ? workRec.getPrefsJson() : "",
                "effectivePrefsJson", workRec != null ? workRec.getPrefsJson() : (globalRec != null ? globalRec.getPrefsJson() : "{}")
        );
    }

    @Transactional
    public Map<String, Object> saveReaderPreferences(YolkPrincipal principal, String readerKind, String scopeType, String workId, String prefsJson) {
        String kind = normalizeReaderKind(readerKind);
        String scope = "WORK".equalsIgnoreCase(scopeType) && workId != null && !workId.isBlank() ? "WORK" : "GLOBAL";
        String targetWorkId = "WORK".equals(scope) ? workId : null;
        String safeJson = (prefsJson == null || prefsJson.isBlank()) ? "{}" : prefsJson;
        String now = Instant.now().toString();

        var existingQuery = writeDsl.selectFrom(ReaderPreferences.READER_PREFERENCES)
                .where(ReaderPreferences.READER_PREFERENCES.USER_ID.eq(principal.userId())
                        .and(ReaderPreferences.READER_PREFERENCES.SCOPE_TYPE.eq(scope))
                        .and(ReaderPreferences.READER_PREFERENCES.READER_KIND.eq(kind)));
        if (targetWorkId != null) {
            existingQuery = existingQuery.and(ReaderPreferences.READER_PREFERENCES.WORK_ID.eq(targetWorkId));
        } else {
            existingQuery = existingQuery.and(ReaderPreferences.READER_PREFERENCES.WORK_ID.isNull());
        }
        ReaderPreferencesRecord existing = existingQuery.fetchOne();
        if (existing != null) {
            writeDsl.update(ReaderPreferences.READER_PREFERENCES)
                    .set(ReaderPreferences.READER_PREFERENCES.PREFS_JSON, safeJson)
                    .set(ReaderPreferences.READER_PREFERENCES.UPDATED_AT, now)
                    .where(ReaderPreferences.READER_PREFERENCES.ID.eq(existing.getId()))
                    .execute();
        } else {
            writeDsl.insertInto(ReaderPreferences.READER_PREFERENCES)
                    .set(ReaderPreferences.READER_PREFERENCES.ID, UUID.randomUUID().toString())
                    .set(ReaderPreferences.READER_PREFERENCES.USER_ID, principal.userId())
                    .set(ReaderPreferences.READER_PREFERENCES.SCOPE_TYPE, scope)
                    .set(ReaderPreferences.READER_PREFERENCES.WORK_ID, targetWorkId)
                    .set(ReaderPreferences.READER_PREFERENCES.READER_KIND, kind)
                    .set(ReaderPreferences.READER_PREFERENCES.PREFS_JSON, safeJson)
                    .set(ReaderPreferences.READER_PREFERENCES.UPDATED_AT, now)
                    .execute();
        }
        return Map.of("readerKind", kind, "scopeType", scope, "prefsJson", safeJson);
    }

    @Transactional
    public void setSeriesHidden(YolkPrincipal principal, String seriesId, boolean hidden) {
        if (hidden) {
            writeDsl.insertInto(UserHiddenSeries.USER_HIDDEN_SERIES)
                    .set(UserHiddenSeries.USER_HIDDEN_SERIES.USER_ID, principal.userId())
                    .set(UserHiddenSeries.USER_HIDDEN_SERIES.SERIES_ID, seriesId)
                    .set(UserHiddenSeries.USER_HIDDEN_SERIES.HIDDEN_AT, Instant.now().toString())
                    .onConflictDoNothing()
                    .execute();
        } else {
            writeDsl.deleteFrom(UserHiddenSeries.USER_HIDDEN_SERIES)
                    .where(UserHiddenSeries.USER_HIDDEN_SERIES.USER_ID.eq(principal.userId())
                            .and(UserHiddenSeries.USER_HIDDEN_SERIES.SERIES_ID.eq(seriesId)))
                    .execute();
        }
    }

    private WorkProgressView loadWorkProgressOn(DSLContext dsl, String userId, String workId) {
        UserWorkProgressRecord wp = dsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId)))
                .fetchOne();
        List<FileProgressView> files = dsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(userId)
                        .and(UserFileProgress.USER_FILE_PROGRESS.WORK_ID.eq(workId)))
                .orderBy(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT.desc())
                .fetch(f -> new FileProgressView(
                        f.getMediaFileId(), f.getPositionData(), f.getPositionHref(), f.getProgressPercent(),
                        f.getCurrentTimeSeconds(), f.getDurationSeconds(), f.getTrackIndex(),
                        f.getSource(), f.getDeviceName(), f.getUpdatedAt()
                ));
        if (wp == null) {
            return new WorkProgressView(workId, "UNSET", false, false, null, 0.0, null, null, 0, null, files);
        }
        return new WorkProgressView(
                workId, wp.getReadStatus(), wp.getIsArchived() == 1, wp.getHideFromContinue() == 1,
                wp.getPersonalRating(), wp.getProgressPercent(), wp.getDateStarted(), wp.getDateFinished(),
                wp.getTimesStarted(), wp.getLastReadAt(), files
        );
    }

    private void upsertWorkProgressOn(
            DSLContext dsl, String userId, String workId, String status, boolean archived, boolean hide,
            Double rating, double pct, String dateStarted, String dateFinished, int timesStarted,
            String lastReadAt, String statusModifiedAt, String now
    ) {
        dsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, userId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                .set(UserWorkProgress.USER_WORK_PROGRESS.IS_ARCHIVED, archived ? 1 : 0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.HIDE_FROM_CONTINUE, hide ? 1 : 0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_STARTED, dateStarted)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, dateFinished)
                .set(UserWorkProgress.USER_WORK_PROGRESS.TIMES_STARTED, timesStarted)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, lastReadAt)
                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, statusModifiedAt)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .doUpdate()
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                .set(UserWorkProgress.USER_WORK_PROGRESS.IS_ARCHIVED, archived ? 1 : 0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.HIDE_FROM_CONTINUE, hide ? 1 : 0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_STARTED, dateStarted)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, dateFinished)
                .set(UserWorkProgress.USER_WORK_PROGRESS.TIMES_STARTED, timesStarted)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, lastReadAt)
                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, statusModifiedAt)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
    }

    private String normalizeReaderKind(String raw) {
        String k = raw == null ? "EBOOK" : raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_READER_KINDS.contains(k)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported readerKind: " + k);
        }
        return k;
    }
}
