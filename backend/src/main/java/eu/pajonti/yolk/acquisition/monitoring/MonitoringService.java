package eu.pajonti.yolk.acquisition.monitoring;

import eu.pajonti.yolk.acquisition.pipeline.DownloadImportService;
import eu.pajonti.yolk.acquisition.search.ReleaseDecisionEngine;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.ImportListsRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.notifications.NotificationEventType;
import eu.pajonti.yolk.notifications.NotificationOutboxService;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/**
 * Author/Series/Work monitoring, future-release Search Holds, Release Calendar,
 * Import Lists (+ Exclusions), Discover Recommendations (+ Dismissals) and automated wanted search.
 */
@Service
public class MonitoringService {

    private static final Set<String> VALID_AUTHOR_MODES = Set.of("all", "future", "latest", "none", "series");

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ReleaseDecisionEngine decisionEngine;
    private final DownloadImportService importService;
    private final NotificationOutboxService notificationOutbox;
    private final SettingsRegistry settingsRegistry;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public MonitoringService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ReleaseDecisionEngine decisionEngine,
            DownloadImportService importService,
            NotificationOutboxService notificationOutbox,
            SettingsRegistry settingsRegistry,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.decisionEngine = decisionEngine;
        this.importService = importService;
        this.notificationOutbox = notificationOutbox;
        this.settingsRegistry = settingsRegistry;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
    }

    public record AuthorMonitoringInput(
            Boolean monitored,
            String monitorMode,
            Integer monitorLatestCount,
            String preferredMediaMode,
            String qualityProfileId,
            String metadataProfileId,
            String editionPreference,
            List<String> preferredNarrators
    ) {}

    public record AuthorMonitoringView(
            String contributorId, String name, boolean monitored, String monitorMode,
            int monitorLatestCount, String preferredMediaMode, String qualityProfileId,
            String metadataProfileId, String editionPreference, List<String> preferredNarrators
    ) {}

    public record WorkMonitoringInput(Boolean monitored, Boolean excluded, String acquisitionStatus) {}

    public record SeriesMonitoringInput(
            Boolean monitored, String monitorMode, String preferredMediaMode,
            String libraryId, String qualityProfileId
    ) {}

    public record SeriesFillResult(String seriesId, int markedWanted, int skippedOwned, int skippedExcluded, int autoGrabbed) {}

    public record CalendarItem(
            String workId, String title, String authorName, String publishedDate, Integer publishedYear,
            String mediaMode, String acquisitionStatus, boolean monitored, String holdUntil, boolean hasFile
    ) {}

    public record SearchHoldView(String workId, String workTitle, String holdUntil, String reason, String createdAt) {}

    public record ImportListView(
            String id, String name, String provider, String sourceRef, String targetLibraryId,
            String mediaMode, int syncIntervalHours, boolean autoMonitor, boolean enabled,
            String lastSyncedAt, String lastError
    ) {}

    public record UpsertImportListInput(
            String name, String provider, String sourceRef, String apiToken, String targetLibraryId,
            String mediaMode, Integer syncIntervalHours, Boolean autoMonitor, Boolean enabled
    ) {}

    public record ImportListExclusionView(String id, String provider, String foreignId, String title, String authorName, String createdAt) {}

    public record RecommendationView(
            String id, String provider, String foreignId, String title, String authorName,
            String coverUrl, Integer publishedYear, String language, String reason, double score
    ) {}

    public record AuthorDiscoverySummary(int authorsChecked, int holdsCreated, int announcementsQueued, int markedWanted) {}

    // ==================== Author / Work / Series Monitoring ====================

    @Transactional
    public AuthorMonitoringView updateAuthorMonitoring(String contributorId, AuthorMonitoringInput input) {
        var existing = writeDsl.selectFrom(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.ID.eq(contributorId))
                .fetchOne();
        if (existing == null) throw new IllegalArgumentException("Contributor not found: " + contributorId);

        boolean monitored = input.monitored() != null ? input.monitored() : existing.getMonitored() == 1;
        String mode = input.monitorMode() != null ? normalizeAuthorMode(input.monitorMode()) : existing.getMonitorMode();
        int latestCount = input.monitorLatestCount() != null ? Math.clamp(input.monitorLatestCount(), 1, 50) : existing.getMonitorLatestCount();
        String mediaMode = input.preferredMediaMode() != null ? input.preferredMediaMode().toUpperCase(Locale.ROOT) : existing.getPreferredMediaMode();
        String editionPref = input.editionPreference() != null ? input.editionPreference().toUpperCase(Locale.ROOT) : existing.getEditionPreference();
        String narratorsJson = input.preferredNarrators() != null ? writeJson(input.preferredNarrators()) : existing.getPreferredNarratorsJson();

        writeDsl.update(Contributors.CONTRIBUTORS)
                .set(Contributors.CONTRIBUTORS.MONITORED, monitored ? 1 : 0)
                .set(Contributors.CONTRIBUTORS.MONITOR_MODE, mode)
                .set(Contributors.CONTRIBUTORS.MONITOR_LATEST_COUNT, latestCount)
                .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, mediaMode)
                .set(Contributors.CONTRIBUTORS.QUALITY_PROFILE_ID, input.qualityProfileId() != null ? blankToNull(input.qualityProfileId()) : existing.getQualityProfileId())
                .set(Contributors.CONTRIBUTORS.METADATA_PROFILE_ID, input.metadataProfileId() != null ? blankToNull(input.metadataProfileId()) : existing.getMetadataProfileId())
                .set(Contributors.CONTRIBUTORS.EDITION_PREFERENCE, editionPref)
                .set(Contributors.CONTRIBUTORS.PREFERRED_NARRATORS_JSON, narratorsJson)
                .set(Contributors.CONTRIBUTORS.UPDATED_AT, Instant.now().toString())
                .where(Contributors.CONTRIBUTORS.ID.eq(contributorId))
                .execute();

        if (monitored) {
            applyAuthorMonitoringPolicy(contributorId, mode, latestCount);
        }
        var updated = writeDsl.selectFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(contributorId)).fetchOne();
        return new AuthorMonitoringView(
                updated.getId(), updated.getName(), updated.getMonitored() == 1, updated.getMonitorMode(),
                updated.getMonitorLatestCount(), updated.getPreferredMediaMode(), updated.getQualityProfileId(),
                updated.getMetadataProfileId(), updated.getEditionPreference(), readStringList(updated.getPreferredNarratorsJson())
        );
    }

    @Transactional
    public Map<String, Object> updateWorkMonitoring(String workId, WorkMonitoringInput input) {
        WorksRecord work = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (work == null) throw new IllegalArgumentException("Work not found: " + workId);
        boolean excluded = input.excluded() != null ? input.excluded() : work.getExcluded() == 1;
        boolean monitored = excluded ? false : (input.monitored() != null ? input.monitored() : work.getMonitored() == 1);
        String status = input.acquisitionStatus() != null
                ? input.acquisitionStatus().toUpperCase(Locale.ROOT)
                : (excluded ? "SKIPPED" : (monitored && "NONE".equals(work.getAcquisitionStatus()) ? "WANTED" : work.getAcquisitionStatus()));

        writeDsl.update(Works.WORKS)
                .set(Works.WORKS.MONITORED, monitored ? 1 : 0)
                .set(Works.WORKS.EXCLUDED, excluded ? 1 : 0)
                .set(Works.WORKS.ACQUISITION_STATUS, status)
                .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                .where(Works.WORKS.ID.eq(workId))
                .execute();

        if (monitored) {
            ensureSearchHoldIfFutureRelease(workId, work.getPublishedDate());
        }
        return Map.of("workId", workId, "monitored", monitored, "excluded", excluded, "acquisitionStatus", status);
    }

    @Transactional
    public Map<String, Object> updateSeriesMonitoring(String seriesId, SeriesMonitoringInput input) {
        String now = Instant.now().toString();
        boolean monitored = input.monitored() == null || input.monitored();
        String mode = (input.monitorMode() == null || input.monitorMode().isBlank()) ? "UPCOMING" : input.monitorMode().trim().toUpperCase(Locale.ROOT);
        String mediaMode = (input.preferredMediaMode() == null || input.preferredMediaMode().isBlank()) ? "EBOOK" : input.preferredMediaMode().trim().toUpperCase(Locale.ROOT);

        writeDsl.insertInto(SeriesMonitoring.SERIES_MONITORING)
                .set(SeriesMonitoring.SERIES_MONITORING.SERIES_ID, seriesId)
                .set(SeriesMonitoring.SERIES_MONITORING.MONITORED, monitored ? 1 : 0)
                .set(SeriesMonitoring.SERIES_MONITORING.MONITOR_MODE, mode)
                .set(SeriesMonitoring.SERIES_MONITORING.PREFERRED_MEDIA_MODE, mediaMode)
                .set(SeriesMonitoring.SERIES_MONITORING.LIBRARY_ID, blankToNull(input.libraryId()))
                .set(SeriesMonitoring.SERIES_MONITORING.QUALITY_PROFILE_ID, blankToNull(input.qualityProfileId()))
                .set(SeriesMonitoring.SERIES_MONITORING.CREATED_AT, now)
                .set(SeriesMonitoring.SERIES_MONITORING.UPDATED_AT, now)
                .onConflict(SeriesMonitoring.SERIES_MONITORING.SERIES_ID)
                .doUpdate()
                .set(SeriesMonitoring.SERIES_MONITORING.MONITORED, monitored ? 1 : 0)
                .set(SeriesMonitoring.SERIES_MONITORING.MONITOR_MODE, mode)
                .set(SeriesMonitoring.SERIES_MONITORING.PREFERRED_MEDIA_MODE, mediaMode)
                .set(SeriesMonitoring.SERIES_MONITORING.LIBRARY_ID, blankToNull(input.libraryId()))
                .set(SeriesMonitoring.SERIES_MONITORING.QUALITY_PROFILE_ID, blankToNull(input.qualityProfileId()))
                .set(SeriesMonitoring.SERIES_MONITORING.UPDATED_AT, now)
                .execute();
        return Map.of("seriesId", seriesId, "monitored", monitored, "monitorMode", mode, "preferredMediaMode", mediaMode);
    }

    /**
     * 1-Click Fill Series: marks every non-excluded, unowned volume in a series as monitored + WANTED
     * (setting future holds where applicable) and optionally triggers auto-grab if globally enabled.
     */
    @Transactional
    public SeriesFillResult fillSeries(String seriesId) {
        List<WorksRecord> works = writeDsl.select(Works.WORKS.fields())
                .from(WorkSeries.WORK_SERIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId))
                .and(Works.WORKS.DELETED_AT.isNull())
                .fetchInto(WorksRecord.class);

        int markedWanted = 0;
        int skippedOwned = 0;
        int skippedExcluded = 0;
        int autoGrabbed = 0;
        boolean autoGrab = settingsRegistry.getBoolean("acquisition.auto_grab_enabled");

        for (WorksRecord w : works) {
            if (w.getExcluded() == 1) {
                skippedExcluded++;
                continue;
            }
            Integer fileCount = writeDsl.selectCount()
                    .from(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId()))
                    .fetchOneInto(Integer.class);
            if (fileCount != null && fileCount > 0) {
                skippedOwned++;
                continue;
            }
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.MONITORED, 1)
                    .set(Works.WORKS.ACQUISITION_STATUS, "WANTED")
                    .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                    .where(Works.WORKS.ID.eq(w.getId()))
                    .execute();
            boolean held = ensureSearchHoldIfFutureRelease(w.getId(), w.getPublishedDate());
            markedWanted++;

            if (autoGrab && !held) {
                if (tryAutoGrabWork(w.getId(), w.getMediaMode())) {
                    autoGrabbed++;
                }
            }
        }
        return new SeriesFillResult(seriesId, markedWanted, skippedOwned, skippedExcluded, autoGrabbed);
    }

    /**
     * Author Discovery task: evaluates all monitored authors, applies their monitoring mode
     * (all / future / latest / series / none), creates search holds on unreleased future books,
     * and enqueues BOOK_ANNOUNCED outbox notifications.
     */
    @Transactional
    public AuthorDiscoverySummary runAuthorDiscovery() {
        var monitoredAuthors = writeDsl.selectFrom(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.MONITORED.eq(1))
                .fetch();
        int holdsCreated = 0;
        int announced = 0;
        int wanted = 0;

        // Clean expired holds first
        String today = LocalDate.now().toString();
        writeDsl.deleteFrom(BookSearchHolds.BOOK_SEARCH_HOLDS)
                .where(BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL.le(today))
                .execute();

        for (var author : monitoredAuthors) {
            var res = applyAuthorMonitoringPolicy(author.getId(), author.getMonitorMode(), author.getMonitorLatestCount());
            holdsCreated += res[0];
            announced += res[1];
            wanted += res[2];
        }
        return new AuthorDiscoverySummary(monitoredAuthors.size(), holdsCreated, announced, wanted);
    }

    @Transactional
    public Map<String, Integer> runSearchWanted() {
        if (!settingsRegistry.getBoolean("acquisition.auto_grab_enabled")) {
            return Map.of("searched", 0, "grabbed", 0, "skippedAutoGrabDisabled", 1);
        }
        String today = LocalDate.now().toString();
        Set<String> heldWorkIds = new HashSet<>(writeDsl.select(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID)
                .from(BookSearchHolds.BOOK_SEARCH_HOLDS)
                .where(BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL.gt(today))
                .fetchInto(String.class));

        List<WorksRecord> wantedWorks = writeDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.MONITORED.eq(1))
                .and(Works.WORKS.EXCLUDED.eq(0))
                .and(Works.WORKS.ACQUISITION_STATUS.eq("WANTED"))
                .and(Works.WORKS.DELETED_AT.isNull())
                .limit(25)
                .fetch();

        int searched = 0;
        int grabbed = 0;
        for (WorksRecord w : wantedWorks) {
            if (heldWorkIds.contains(w.getId())) continue;
            searched++;
            if (tryAutoGrabWork(w.getId(), w.getMediaMode())) {
                grabbed++;
            }
        }
        return Map.of("searched", searched, "grabbed", grabbed);
    }

    private int[] applyAuthorMonitoringPolicy(String contributorId, String mode, int latestCount) {
        if ("none".equalsIgnoreCase(mode)) return new int[]{0, 0, 0};

        List<WorksRecord> works = writeDsl.select(Works.WORKS.fields())
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(contributorId))
                .and(Works.WORKS.DELETED_AT.isNull())
                .and(Works.WORKS.EXCLUDED.eq(0))
                .orderBy(Works.WORKS.PUBLISHED_DATE.desc().nullsLast(), Works.WORKS.PUBLISHED_YEAR.desc().nullsLast())
                .fetchInto(WorksRecord.class);

        Set<String> seriesWorkIds = "series".equalsIgnoreCase(mode)
                ? new HashSet<>(writeDsl.select(WorkSeries.WORK_SERIES.WORK_ID).from(WorkSeries.WORK_SERIES).fetchInto(String.class))
                : Set.of();

        LocalDate today = LocalDate.now();
        int holdsCreated = 0;
        int announced = 0;
        int markedWanted = 0;

        for (int i = 0; i < works.size(); i++) {
            WorksRecord w = works.get(i);
            LocalDate pubDate = parseDateOpt(w.getPublishedDate());
            boolean isFuture = pubDate != null && pubDate.isAfter(today);

            boolean shouldMonitor = switch (mode.toLowerCase(Locale.ROOT)) {
                case "all" -> true;
                case "future" -> isFuture;
                case "latest" -> i < latestCount;
                case "series" -> seriesWorkIds.contains(w.getId());
                default -> false;
            };
            if (!shouldMonitor) continue;

            Integer files = writeDsl.selectCount().from(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId())).fetchOneInto(Integer.class);
            if (files != null && files > 0) continue;

            if (w.getMonitored() == 0 || !"WANTED".equals(w.getAcquisitionStatus())) {
                writeDsl.update(Works.WORKS)
                        .set(Works.WORKS.MONITORED, 1)
                        .set(Works.WORKS.ACQUISITION_STATUS, "WANTED")
                        .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                        .where(Works.WORKS.ID.eq(w.getId()))
                        .execute();
                markedWanted++;
            }

            if (isFuture) {
                boolean createdHold = ensureSearchHoldIfFutureRelease(w.getId(), w.getPublishedDate());
                if (createdHold) {
                    holdsCreated++;
                    notificationOutbox.enqueueOn(writeDsl, NotificationEventType.BOOK_ANNOUNCED,
                            "Nouvelle sortie annoncée : {{title}}",
                            "{{title}} est prévu pour le {{date}} (Search Hold actif jusqu'à la sortie).",
                            Map.of("title", w.getTitle(), "date", w.getPublishedDate(), "workId", w.getId()));
                    announced++;
                }
            }
        }
        return new int[]{holdsCreated, announced, markedWanted};
    }

    public boolean ensureSearchHoldIfFutureRelease(String workId, String publishedDate) {
        LocalDate pub = parseDateOpt(publishedDate);
        if (pub == null || !pub.isAfter(LocalDate.now())) return false;

        boolean exists = writeDsl.fetchExists(
                writeDsl.selectOne().from(BookSearchHolds.BOOK_SEARCH_HOLDS)
                        .where(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID.eq(workId))
        );
        if (exists) return false;

        writeDsl.insertInto(BookSearchHolds.BOOK_SEARCH_HOLDS)
                .set(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID, workId)
                .set(BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL, pub.toString())
                .set(BookSearchHolds.BOOK_SEARCH_HOLDS.REASON, "FUTURE_RELEASE")
                .set(BookSearchHolds.BOOK_SEARCH_HOLDS.CREATED_AT, Instant.now().toString())
                .execute();
        return true;
    }

    private boolean tryAutoGrabWork(String workId, String mediaMode) {
        String slot = "AUDIOBOOK".equalsIgnoreCase(mediaMode) ? "AUDIOBOOK" : ("COMIC".equalsIgnoreCase(mediaMode) ? "COMIC" : "EBOOK");
        try {
            var res = decisionEngine.searchWork(workId, slot, true);
            if (!res.accepted().isEmpty()) {
                var best = res.accepted().getFirst();
                var r = best.release();
                importService.grabRelease(new DownloadImportService.GrabInput(
                        workId, slot, r.indexerId(), null, r.protocol(), r.title(), r.guid(),
                        r.downloadUrl(), r.infoHash(), r.sizeBytes(), r.detectedFormat(),
                        best.score().total(), best.isUpgrade(), best.meetsCutoff(), true, false, null, null
                ));
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ==================== Calendar & Holds ====================

    public List<CalendarItem> getCalendar(String fromDate, String toDate) {
        String from = (fromDate == null || fromDate.isBlank()) ? LocalDate.now().minusMonths(2).toString() : fromDate;
        String to = (toDate == null || toDate.isBlank()) ? LocalDate.now().plusMonths(12).toString() : toDate;

        Map<String, String> holds = readDsl.selectFrom(BookSearchHolds.BOOK_SEARCH_HOLDS)
                .fetchMap(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID, BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL);

        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull())
                .and(Works.WORKS.PUBLISHED_DATE.isNotNull())
                .and(Works.WORKS.PUBLISHED_DATE.ge(from))
                .and(Works.WORKS.PUBLISHED_DATE.le(to))
                .and(Works.WORKS.MONITORED.eq(1).or(Works.WORKS.ACQUISITION_STATUS.ne("NONE")))
                .orderBy(Works.WORKS.PUBLISHED_DATE.asc())
                .limit(200)
                .fetch();

        List<CalendarItem> out = new ArrayList<>();
        for (WorksRecord w : works) {
            String author = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                    .from(WorkContributors.WORK_CONTRIBUTORS)
                    .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(w.getId()))
                    .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                    .limit(1)
                    .fetchOneInto(String.class);
            boolean hasFile = readDsl.fetchExists(readDsl.selectOne().from(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId())));
            out.add(new CalendarItem(
                    w.getId(), w.getTitle(), author, w.getPublishedDate(), w.getPublishedYear(),
                    w.getMediaMode(), w.getAcquisitionStatus(), w.getMonitored() == 1,
                    holds.get(w.getId()), hasFile
            ));
        }
        return out;
    }

    public List<SearchHoldView> listHolds() {
        return readDsl.select(BookSearchHolds.BOOK_SEARCH_HOLDS.fields())
                .select(Works.WORKS.TITLE)
                .from(BookSearchHolds.BOOK_SEARCH_HOLDS)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID))
                .orderBy(BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL.asc())
                .fetch(r -> new SearchHoldView(
                        r.get(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID),
                        r.get(Works.WORKS.TITLE),
                        r.get(BookSearchHolds.BOOK_SEARCH_HOLDS.HOLD_UNTIL),
                        r.get(BookSearchHolds.BOOK_SEARCH_HOLDS.REASON),
                        r.get(BookSearchHolds.BOOK_SEARCH_HOLDS.CREATED_AT)
                ));
    }

    @Transactional
    public void removeHold(String workId) {
        writeDsl.deleteFrom(BookSearchHolds.BOOK_SEARCH_HOLDS).where(BookSearchHolds.BOOK_SEARCH_HOLDS.WORK_ID.eq(workId)).execute();
    }

    // ==================== Import Lists & Exclusions ====================

    public List<ImportListView> listImportLists() {
        return readDsl.selectFrom(ImportLists.IMPORT_LISTS)
                .orderBy(ImportLists.IMPORT_LISTS.NAME.asc())
                .fetch(this::toImportListView);
    }

    @Transactional
    public ImportListView createImportList(UpsertImportListInput input) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String provider = (input.provider() == null || input.provider().isBlank()) ? "CUSTOM_URL" : input.provider().trim().toUpperCase(Locale.ROOT);
        if ("CUSTOM_URL".equals(provider) && input.sourceRef() != null) {
            ssrfGuard.validateUri(URI.create(input.sourceRef().trim()), SsrfGuard.Policy.SERVICE);
        }
        writeDsl.insertInto(ImportLists.IMPORT_LISTS)
                .set(ImportLists.IMPORT_LISTS.ID, id)
                .set(ImportLists.IMPORT_LISTS.NAME, requireNonBlank(input.name(), "name"))
                .set(ImportLists.IMPORT_LISTS.PROVIDER, provider)
                .set(ImportLists.IMPORT_LISTS.SOURCE_REF, requireNonBlank(input.sourceRef(), "sourceRef"))
                .set(ImportLists.IMPORT_LISTS.API_TOKEN_ENC, input.apiToken() != null && !input.apiToken().isBlank() ? crypto.encrypt(input.apiToken().trim()) : null)
                .set(ImportLists.IMPORT_LISTS.TARGET_LIBRARY_ID, blankToNull(input.targetLibraryId()))
                .set(ImportLists.IMPORT_LISTS.MEDIA_MODE, input.mediaMode() == null ? "EBOOK" : input.mediaMode().toUpperCase(Locale.ROOT))
                .set(ImportLists.IMPORT_LISTS.SYNC_INTERVAL_HOURS, input.syncIntervalHours() == null ? 24 : Math.clamp(input.syncIntervalHours(), 1, 720))
                .set(ImportLists.IMPORT_LISTS.AUTO_MONITOR, Boolean.FALSE.equals(input.autoMonitor()) ? 0 : 1)
                .set(ImportLists.IMPORT_LISTS.ENABLED, Boolean.FALSE.equals(input.enabled()) ? 0 : 1)
                .set(ImportLists.IMPORT_LISTS.CREATED_AT, now)
                .set(ImportLists.IMPORT_LISTS.UPDATED_AT, now)
                .execute();
        return toImportListView(writeDsl.selectFrom(ImportLists.IMPORT_LISTS).where(ImportLists.IMPORT_LISTS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteImportList(String id) {
        writeDsl.deleteFrom(ImportLists.IMPORT_LISTS).where(ImportLists.IMPORT_LISTS.ID.eq(id)).execute();
    }

    @Transactional
    public Map<String, Object> syncImportList(String id) {
        ImportListsRecord list = writeDsl.selectFrom(ImportLists.IMPORT_LISTS).where(ImportLists.IMPORT_LISTS.ID.eq(id)).fetchOne();
        if (list == null) throw new IllegalArgumentException("Import list not found");
        String now = Instant.now().toString();
        try {
            URI uri = URI.create(list.getSourceRef());
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET();
            if (list.getApiTokenEnc() != null) {
                req.header("Authorization", "Bearer " + crypto.decrypt(list.getApiTokenEnc()));
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Import list HTTP " + resp.statusCode());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode items = root.isArray() ? root : root.path("items");
            int added = 0;
            int skippedExcluded = 0;
            if (items.isArray()) {
                for (JsonNode item : items) {
                    String fid = item.path("id").asText(item.path("foreignId").asText(item.path("isbn").asText("")));
                    String title = item.path("title").asText("");
                    if (title.isBlank()) continue;
                    if (!fid.isBlank() && isExcluded(list.getProvider(), fid)) {
                        skippedExcluded++;
                        continue;
                    }
                    String recId = UUID.randomUUID().toString();
                    writeDsl.insertInto(Recommendations.RECOMMENDATIONS)
                            .set(Recommendations.RECOMMENDATIONS.ID, recId)
                            .set(Recommendations.RECOMMENDATIONS.PROVIDER, list.getProvider())
                            .set(Recommendations.RECOMMENDATIONS.FOREIGN_ID, fid.isBlank() ? TextNormalizer.foldForSearch(title) : fid)
                            .set(Recommendations.RECOMMENDATIONS.TITLE, title)
                            .set(Recommendations.RECOMMENDATIONS.AUTHOR_NAME, item.path("author").asText(null))
                            .set(Recommendations.RECOMMENDATIONS.COVER_URL, item.path("coverUrl").asText(null))
                            .set(Recommendations.RECOMMENDATIONS.PUBLISHED_YEAR, item.has("year") ? item.path("year").asInt() : null)
                            .set(Recommendations.RECOMMENDATIONS.LANGUAGE, item.path("language").asText("fr"))
                            .set(Recommendations.RECOMMENDATIONS.REASON, "Import list: " + list.getName())
                            .set(Recommendations.RECOMMENDATIONS.SCORE, item.path("score").asDouble(80.0))
                            .set(Recommendations.RECOMMENDATIONS.CREATED_AT, now)
                            .onConflict(Recommendations.RECOMMENDATIONS.PROVIDER, Recommendations.RECOMMENDATIONS.FOREIGN_ID)
                            .doNothing()
                            .execute();
                    added++;
                }
            }
            writeDsl.update(ImportLists.IMPORT_LISTS)
                    .set(ImportLists.IMPORT_LISTS.LAST_SYNCED_AT, now)
                    .set(ImportLists.IMPORT_LISTS.LAST_ERROR, (String) null)
                    .set(ImportLists.IMPORT_LISTS.UPDATED_AT, now)
                    .where(ImportLists.IMPORT_LISTS.ID.eq(id))
                    .execute();
            return Map.of("ok", true, "added", added, "skippedExcluded", skippedExcluded);
        } catch (Exception e) {
            writeDsl.update(ImportLists.IMPORT_LISTS)
                    .set(ImportLists.IMPORT_LISTS.LAST_ERROR, e.getMessage())
                    .set(ImportLists.IMPORT_LISTS.UPDATED_AT, now)
                    .where(ImportLists.IMPORT_LISTS.ID.eq(id))
                    .execute();
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    public List<ImportListExclusionView> listExclusions() {
        return readDsl.selectFrom(ImportListExclusions.IMPORT_LIST_EXCLUSIONS)
                .orderBy(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.CREATED_AT.desc())
                .fetch(r -> new ImportListExclusionView(r.getId(), r.getProvider(), r.getForeignId(), r.getTitle(), r.getAuthorName(), r.getCreatedAt()));
    }

    @Transactional
    public ImportListExclusionView addExclusion(String provider, String foreignId, String title, String authorName) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(ImportListExclusions.IMPORT_LIST_EXCLUSIONS)
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.ID, id)
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.PROVIDER, requireNonBlank(provider, "provider"))
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.FOREIGN_ID, requireNonBlank(foreignId, "foreignId"))
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.TITLE, requireNonBlank(title, "title"))
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.AUTHOR_NAME, authorName)
                .set(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.CREATED_AT, now)
                .onConflict(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.PROVIDER, ImportListExclusions.IMPORT_LIST_EXCLUSIONS.FOREIGN_ID)
                .doNothing()
                .execute();
        return new ImportListExclusionView(id, provider, foreignId, title, authorName, now);
    }

    @Transactional
    public void deleteExclusion(String id) {
        writeDsl.deleteFrom(ImportListExclusions.IMPORT_LIST_EXCLUSIONS).where(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.ID.eq(id)).execute();
    }

    // ==================== Discover & Dismissals ====================

    public List<RecommendationView> listDiscover(String userId) {
        Set<String> dismissedWorks = new HashSet<>();
        Set<String> dismissedAuthors = new HashSet<>();
        if (userId != null) {
            readDsl.selectFrom(RecommendationDismissals.RECOMMENDATION_DISMISSALS)
                    .where(RecommendationDismissals.RECOMMENDATION_DISMISSALS.USER_ID.eq(userId))
                    .fetch()
                    .forEach(d -> {
                        if ("AUTHOR".equalsIgnoreCase(d.getTargetType())) dismissedAuthors.add(d.getTargetKey().toLowerCase(Locale.ROOT));
                        else dismissedWorks.add(d.getTargetKey());
                    });
        }
        return readDsl.selectFrom(Recommendations.RECOMMENDATIONS)
                .orderBy(Recommendations.RECOMMENDATIONS.SCORE.desc(), Recommendations.RECOMMENDATIONS.CREATED_AT.desc())
                .limit(100)
                .fetch()
                .stream()
                .filter(r -> !dismissedWorks.contains(r.getId()) && !dismissedWorks.contains(r.getForeignId()))
                .filter(r -> r.getAuthorName() == null || !dismissedAuthors.contains(r.getAuthorName().toLowerCase(Locale.ROOT)))
                .map(r -> new RecommendationView(
                        r.getId(), r.getProvider(), r.getForeignId(), r.getTitle(), r.getAuthorName(),
                        r.getCoverUrl(), r.getPublishedYear(), r.getLanguage(), r.getReason(),
                        r.getScore() == null ? 0.0 : r.getScore()
                ))
                .toList();
    }

    @Transactional
    public void dismissRecommendation(String userId, String targetType, String targetKey) {
        String type = "AUTHOR".equalsIgnoreCase(targetType) ? "AUTHOR" : "WORK";
        writeDsl.insertInto(RecommendationDismissals.RECOMMENDATION_DISMISSALS)
                .set(RecommendationDismissals.RECOMMENDATION_DISMISSALS.ID, UUID.randomUUID().toString())
                .set(RecommendationDismissals.RECOMMENDATION_DISMISSALS.USER_ID, userId)
                .set(RecommendationDismissals.RECOMMENDATION_DISMISSALS.TARGET_TYPE, type)
                .set(RecommendationDismissals.RECOMMENDATION_DISMISSALS.TARGET_KEY, requireNonBlank(targetKey, "targetKey"))
                .set(RecommendationDismissals.RECOMMENDATION_DISMISSALS.CREATED_AT, Instant.now().toString())
                .onConflict(RecommendationDismissals.RECOMMENDATION_DISMISSALS.USER_ID,
                        RecommendationDismissals.RECOMMENDATION_DISMISSALS.TARGET_TYPE,
                        RecommendationDismissals.RECOMMENDATION_DISMISSALS.TARGET_KEY)
                .doNothing()
                .execute();
    }

    private boolean isExcluded(String provider, String foreignId) {
        return writeDsl.fetchExists(
                writeDsl.selectOne().from(ImportListExclusions.IMPORT_LIST_EXCLUSIONS)
                        .where(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.PROVIDER.eq(provider))
                        .and(ImportListExclusions.IMPORT_LIST_EXCLUSIONS.FOREIGN_ID.eq(foreignId))
        );
    }

    private ImportListView toImportListView(ImportListsRecord r) {
        return new ImportListView(
                r.getId(), r.getName(), r.getProvider(), r.getSourceRef(), r.getTargetLibraryId(),
                r.getMediaMode(), r.getSyncIntervalHours(), r.getAutoMonitor() == 1,
                r.getEnabled() == 1, r.getLastSyncedAt(), r.getLastError()
        );
    }

    private static String normalizeAuthorMode(String mode) {
        String lower = mode.trim().toLowerCase(Locale.ROOT);
        if (!VALID_AUTHOR_MODES.contains(lower)) {
            throw new IllegalArgumentException("monitorMode must be one of " + VALID_AUTHOR_MODES);
        }
        return lower;
    }

    private static LocalDate parseDateOpt(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            String trimmed = iso.trim();
            if (trimmed.length() >= 10) return LocalDate.parse(trimmed.substring(0, 10));
            if (trimmed.length() == 4) return LocalDate.of(Integer.parseInt(trimmed), 1, 1);
        } catch (Exception ignored) {}
        return null;
    }

    private static String blankToNull(String s) { return (s == null || s.isBlank()) ? null : s.trim(); }
    private static String requireNonBlank(String s, String field) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException(field + " is required");
        return s.trim();
    }

    private List<String> readStringList(String json) {
        try { return objectMapper.readValue(json, new TypeReference<>() {}); } catch (Exception e) { return List.of(); }
    }

    private String writeJson(Object obj) {
        try { return objectMapper.writeValueAsString(obj); } catch (Exception e) { return "[]"; }
    }
}
