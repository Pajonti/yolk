package eu.pajonti.yolk.podcasts;

import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.audio.tools.FfmpegMetadataFormatter;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.extractors.AudioExtractor;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.PodcastEpisodesRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastsRecord;
import eu.pajonti.yolk.notifications.NotificationEventType;
import eu.pajonti.yolk.notifications.NotificationOutboxService;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Full Podcast Manager:
 * - Subscribe via RSS URL or iTunes 31-region search, OPML import/export
 * - Serialized episode downloader with WS progress + FFmpeg -c:a copy metadata/cover/chapter tagging pipe (with raw fallback)
 * - Mutualized @Scheduled cron auto-download sweep enforcing max_new_episodes
 * - Rolling retention (max_episodes_to_keep) purging oldest files, DB rows, playlist items & progress
 * - Dead-feed circuit-breaker disabling auto_download + enqueuing Outbox notification after N consecutive failures
 * - Quick Match local audio files & batch actions (mark finished, delete DB/disk, STORED ZIP download)
 */
@Service
public class PodcastService {

    private static final Logger log = LoggerFactory.getLogger(PodcastService.class);
    private static final Set<String> AUDIO_EXTS = Set.of("mp3", "m4a", "m4b", "opus", "ogg", "flac", "wav");
    private static final long MAX_FEED_BYTES = 10L * 1024 * 1024;
    private static final long MAX_COVER_BYTES = 10L * 1024 * 1024;

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final LibraryService libraryService;
    private final PodcastRssParser rssParser;
    private final AudioExtractor audioExtractor;
    private final SsrfGuard ssrfGuard;
    private final RealtimeEventBus eventBus;
    private final NotificationOutboxService notificationOutbox;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, Object> podcastDownloadLocks = new ConcurrentHashMap<>();
    private final boolean allowLoopbackFeedsProp;
    private volatile boolean allowLoopbackFeedsOverride = false;

    public PodcastService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            YolkProperties properties,
            SettingsRegistry settingsRegistry,
            LibraryService libraryService,
            PodcastRssParser rssParser,
            AudioExtractor audioExtractor,
            SsrfGuard ssrfGuard,
            RealtimeEventBus eventBus,
            NotificationOutboxService notificationOutbox,
            AuditService auditService,
            ObjectMapper objectMapper,
            @Value("${yolk.ssrf.allow-loopback-feeds:false}") boolean allowLoopbackFeedsProp
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.libraryService = libraryService;
        this.rssParser = rssParser;
        this.audioExtractor = audioExtractor;
        this.ssrfGuard = ssrfGuard;
        this.eventBus = eventBus;
        this.notificationOutbox = notificationOutbox;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.allowLoopbackFeedsProp = allowLoopbackFeedsProp;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** Package-private test hook allowing loopback mock RSS servers during JUnit integration tests. */
    void setAllowLoopbackFeedsForTest(boolean allow) {
        this.allowLoopbackFeedsOverride = allow;
    }

    // ---- DTOs ----

    public record PodcastSummaryView(
            String id,
            String libraryId,
            String title,
            String author,
            String description,
            String feedUrl,
            String coverUrl,
            String itunesId,
            String language,
            String podcastType,
            boolean explicit,
            boolean autoDownload,
            String autoDownloadCron,
            int maxEpisodesToKeep,
            int maxNewEpisodes,
            String lastEpisodeCheckAt,
            int failedCheckCount,
            String lastError,
            List<String> genres,
            List<String> tags,
            int downloadedEpisodeCount,
            String addedAt
    ) {}

    public record EpisodeProgressView(
            double currentTimeSeconds,
            double durationSeconds,
            double progressPercent,
            boolean isFinished,
            String updatedAt
    ) {}

    public record PodcastEpisodeView(
            String id,
            String podcastId,
            String guid,
            String season,
            String episodeNumber,
            String episodeType,
            String title,
            String subtitle,
            String description,
            String pubDate,
            String publishedAt,
            String enclosureUrl,
            long enclosureSizeBytes,
            String enclosureType,
            long fileSizeBytes,
            double durationSeconds,
            boolean isDownloaded,
            String streamUrl,
            List<AudioPlaybackService.AudioChapterView> chapters,
            EpisodeProgressView progress
    ) {}

    public record PodcastDetailView(
            PodcastSummaryView podcast,
            List<PodcastEpisodeView> episodes
    ) {}

    public record RemoteEpisodeView(
            String guid,
            String title,
            String subtitle,
            String description,
            String season,
            String episodeNumber,
            String episodeType,
            String pubDate,
            String publishedAt,
            String enclosureUrl,
            long enclosureSizeBytes,
            String enclosureType,
            double durationSeconds,
            int chapterCount,
            boolean alreadyDownloaded,
            String existingEpisodeId
    ) {}

    public record FeedCheckResult(
            String podcastId,
            String checkedAt,
            int totalRemoteEpisodes,
            int alreadyDownloadedCount,
            List<RemoteEpisodeView> remoteEpisodes
    ) {}

    public record SubscribePodcastRequest(
            String libraryId,
            String feedUrl,
            String itunesId,
            String itunesPageUrl,
            boolean autoDownload,
            String autoDownloadCron,
            Integer maxEpisodesToKeep,
            Integer maxNewEpisodes,
            boolean downloadLatestNow
    ) {}

    public record UpdatePodcastRequest(
            String title,
            String author,
            String description,
            String podcastType,
            Boolean autoDownload,
            String autoDownloadCron,
            Integer maxEpisodesToKeep,
            Integer maxNewEpisodes,
            List<String> genres,
            List<String> tags
    ) {}

    public record DownloadEpisodeInput(
            String guid,
            String title,
            String subtitle,
            String description,
            String season,
            String episodeNumber,
            String episodeType,
            String pubDate,
            String publishedAt,
            String enclosureUrl,
            long enclosureSizeBytes,
            String enclosureType,
            double durationSeconds,
            String chaptersJsonUrl,
            List<AudioPlaybackService.AudioChapterView> chapters
    ) {}

    public record DownloadBatchResult(
            String podcastId,
            int downloadedCount,
            int purgedByRetentionCount,
            List<PodcastEpisodeView> episodes
    ) {}

    public record BatchEpisodeActionRequest(
            String action, // MARK_FINISHED | MARK_UNFINISHED | DELETE_DB_ONLY | DELETE_DISK_AND_DB
            List<String> episodeIds
    ) {}

    public record OpmlImportRequest(
            String libraryId,
            List<String> feedUrls,
            boolean autoDownload,
            String autoDownloadCron,
            Integer maxEpisodesToKeep
    ) {}

    public record SweepResult(
            int podcastsChecked,
            int episodesDownloaded,
            int episodesPurged,
            int feedsDisabledByCircuitBreaker
    ) {}

    // ---- Queries ----

    public List<PodcastSummaryView> listPodcasts(YolkPrincipal principal, String libraryId, String query) {
        Set<String> accessible = principal.isAdmin() ? null : libraryService.resolveAccessibleLibraryIds(principal);
        if (accessible != null && accessible.isEmpty()) {
            return List.of();
        }

        Set<String> ftsMatchIds = null;
        if (query != null && !query.isBlank()) {
            String ftsQuery = buildFtsMatchQuery(query);
            if (!ftsQuery.isBlank()) {
                ftsMatchIds = new HashSet<>(readDsl.resultQuery(
                        "SELECT podcast_id FROM podcasts_fts WHERE podcasts_fts MATCH ? LIMIT 200", ftsQuery
                ).fetchInto(String.class));
                if (ftsMatchIds.isEmpty()) return List.of();
            }
        }

        org.jooq.Condition cond = org.jooq.impl.DSL.trueCondition();
        if (libraryId != null && !libraryId.isBlank()) {
            if (accessible != null && !accessible.contains(libraryId)) return List.of();
            cond = cond.and(Podcasts.PODCASTS.LIBRARY_ID.eq(libraryId));
        } else if (accessible != null) {
            cond = cond.and(Podcasts.PODCASTS.LIBRARY_ID.in(accessible));
        }
        if (ftsMatchIds != null) {
            cond = cond.and(Podcasts.PODCASTS.ID.in(ftsMatchIds));
        }

        List<PodcastsRecord> rows = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(cond)
                .orderBy(Podcasts.PODCASTS.SORT_TITLE.asc())
                .fetch();

        Map<String, Integer> counts = new HashMap<>();
        for (var r : readDsl.select(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID, org.jooq.impl.DSL.count())
                .from(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1))
                .groupBy(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID)
                .fetch()) {
            counts.put(r.value1(), r.value2());
        }

        return rows.stream().map(r -> toSummaryView(r, counts.getOrDefault(r.getId(), 0))).toList();
    }

    public PodcastDetailView getPodcast(YolkPrincipal principal, String podcastId) {
        PodcastsRecord pod = requireVisiblePodcast(principal, podcastId);
        List<PodcastEpisodesRecord> eps = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .orderBy(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT.desc(), PodcastEpisodes.PODCAST_EPISODES.ADDED_AT.desc())
                .fetch();

        Map<String, EpisodeProgressView> progMap = new HashMap<>();
        for (var pr : readDsl.selectFrom(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(principal.userId()))
                .fetch()) {
            progMap.put(pr.getPodcastEpisodeId(), new EpisodeProgressView(
                    pr.getCurrentTimeSeconds(), pr.getDurationSeconds(), pr.getProgressPercent(),
                    pr.getIsFinished() == 1, pr.getUpdatedAt()
            ));
        }

        int downloaded = (int) eps.stream().filter(e -> e.getIsDownloaded() == 1).count();
        List<PodcastEpisodeView> epViews = eps.stream()
                .map(e -> toEpisodeView(e, progMap.get(e.getId())))
                .toList();
        return new PodcastDetailView(toSummaryView(pod, downloaded), epViews);
    }

    public Optional<Path> resolveCoverFile(String podcastId) {
        PodcastsRecord pod = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(Podcasts.PODCASTS.ID.eq(podcastId)).fetchOne();
        if (pod == null || pod.getCoverPath() == null || pod.getCoverPath().isBlank()) {
            return Optional.empty();
        }
        Path root = podcastCoversDir();
        Path candidate = root.resolve(pod.getCoverPath()).normalize();
        if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    // ---- Subscribe / Update / Delete ----

    public PodcastDetailView subscribe(YolkPrincipal principal, SubscribePodcastRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission to add podcasts");
        }
        if (req.feedUrl() == null || req.feedUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "feedUrl is required");
        }
        String libraryId = resolveOrCreatePodcastLibrary(req.libraryId());

        // Prevent duplicate subscription in same library
        boolean exists = readDsl.fetchExists(
                readDsl.selectOne().from(Podcasts.PODCASTS)
                        .where(Podcasts.PODCASTS.LIBRARY_ID.eq(libraryId))
                        .and(Podcasts.PODCASTS.FEED_URL.eq(req.feedUrl().trim()))
        );
        if (exists) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Already subscribed to this podcast feed in this library");
        }

        PodcastRssParser.ParsedPodcastFeed parsed = fetchAndParseFeed(req.feedUrl().trim());
        String podcastId = UUID.randomUUID().toString();
        String relPath = sanitizeSegment(parsed.title()) + "-" + podcastId.substring(0, 8);
        Path podDir = resolvePodcastDirectory(libraryId, relPath);
        try {
            Files.createDirectories(podDir);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to create podcast folder");
        }

        String coverRelPath = null;
        if (parsed.imageUrl() != null && !parsed.imageUrl().isBlank()) {
            coverRelPath = downloadPodcastCover(podcastId, parsed.imageUrl());
        }

        String cron = (req.autoDownloadCron() != null && !req.autoDownloadCron().isBlank())
                ? req.autoDownloadCron().trim()
                : settingsRegistry.getString("podcasts.default_cron");
        validateFiveFieldCron(cron);

        int maxKeep = req.maxEpisodesToKeep() != null
                ? Math.max(0, req.maxEpisodesToKeep())
                : settingsRegistry.getInt("podcasts.default_max_episodes_to_keep");
        int maxNew = req.maxNewEpisodes() != null ? Math.clamp(req.maxNewEpisodes(), 1, 50) : 3;
        String now = Instant.now().toString();

        writeDsl.insertInto(Podcasts.PODCASTS)
                .set(Podcasts.PODCASTS.ID, podcastId)
                .set(Podcasts.PODCASTS.LIBRARY_ID, libraryId)
                .set(Podcasts.PODCASTS.REL_PATH, relPath)
                .set(Podcasts.PODCASTS.TITLE, parsed.title())
                .set(Podcasts.PODCASTS.SORT_TITLE, TextNormalizer.titleSortKey(parsed.title()))
                .set(Podcasts.PODCASTS.AUTHOR, parsed.author())
                .set(Podcasts.PODCASTS.DESCRIPTION, parsed.description())
                .set(Podcasts.PODCASTS.FEED_URL, req.feedUrl().trim())
                .set(Podcasts.PODCASTS.IMAGE_URL, parsed.imageUrl())
                .set(Podcasts.PODCASTS.COVER_PATH, coverRelPath)
                .set(Podcasts.PODCASTS.ITUNES_ID, req.itunesId())
                .set(Podcasts.PODCASTS.ITUNES_PAGE_URL, req.itunesPageUrl())
                .set(Podcasts.PODCASTS.LANGUAGE, parsed.language())
                .set(Podcasts.PODCASTS.PODCAST_TYPE, parsed.podcastType())
                .set(Podcasts.PODCASTS.EXPLICIT, parsed.explicit() ? 1 : 0)
                .set(Podcasts.PODCASTS.AUTO_DOWNLOAD, req.autoDownload() ? 1 : 0)
                .set(Podcasts.PODCASTS.AUTO_DOWNLOAD_CRON, cron)
                .set(Podcasts.PODCASTS.MAX_EPISODES_TO_KEEP, maxKeep)
                .set(Podcasts.PODCASTS.MAX_NEW_EPISODES, maxNew)
                .set(Podcasts.PODCASTS.LAST_EPISODE_CHECK_AT, now)
                .set(Podcasts.PODCASTS.FAILED_CHECK_COUNT, 0)
                .set(Podcasts.PODCASTS.GENRES_JSON, toJson(parsed.genres()))
                .set(Podcasts.PODCASTS.TAGS_JSON, "[]")
                .set(Podcasts.PODCASTS.ADDED_AT, now)
                .set(Podcasts.PODCASTS.UPDATED_AT, now)
                .execute();

        auditService.record(AuditAction.PODCAST_ADDED, "INFO", principal, "PODCAST", podcastId, null, null,
                Map.of("title", parsed.title(), "feedUrl", req.feedUrl().trim()));

        if (req.downloadLatestNow() && !parsed.episodes().isEmpty()) {
            PodcastRssParser.ParsedEpisode latest = parsed.episodes().getFirst();
            if (latest.enclosureUrl() != null) {
                downloadEpisodes(principal, podcastId, List.of(toDownloadInput(latest)));
            }
        }

        return getPodcast(principal, podcastId);
    }

    public PodcastDetailView updatePodcast(YolkPrincipal principal, String podcastId, UpdatePodcastRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission to edit podcasts");
        }
        PodcastsRecord existing = requireVisiblePodcast(principal, podcastId);
        if (req.autoDownloadCron() != null && !req.autoDownloadCron().isBlank()) {
            validateFiveFieldCron(req.autoDownloadCron().trim());
        }
        var upd = writeDsl.update(Podcasts.PODCASTS)
                .set(Podcasts.PODCASTS.UPDATED_AT, Instant.now().toString());
        if (req.title() != null && !req.title().isBlank()) {
            upd = upd.set(Podcasts.PODCASTS.TITLE, req.title().trim())
                    .set(Podcasts.PODCASTS.SORT_TITLE, TextNormalizer.titleSortKey(req.title().trim()));
        }
        if (req.author() != null) upd = upd.set(Podcasts.PODCASTS.AUTHOR, req.author().trim());
        if (req.description() != null) upd = upd.set(Podcasts.PODCASTS.DESCRIPTION, req.description().trim());
        if (req.podcastType() != null && ("episodic".equalsIgnoreCase(req.podcastType()) || "serial".equalsIgnoreCase(req.podcastType()))) {
            upd = upd.set(Podcasts.PODCASTS.PODCAST_TYPE, req.podcastType().toLowerCase(Locale.ROOT));
        }
        if (req.autoDownload() != null) {
            upd = upd.set(Podcasts.PODCASTS.AUTO_DOWNLOAD, req.autoDownload() ? 1 : 0);
            if (req.autoDownload()) {
                upd = upd.set(Podcasts.PODCASTS.FAILED_CHECK_COUNT, 0)
                        .set(Podcasts.PODCASTS.LAST_ERROR, (String) null);
            }
        }
        if (req.autoDownloadCron() != null && !req.autoDownloadCron().isBlank()) {
            upd = upd.set(Podcasts.PODCASTS.AUTO_DOWNLOAD_CRON, req.autoDownloadCron().trim());
        }
        if (req.maxEpisodesToKeep() != null) {
            upd = upd.set(Podcasts.PODCASTS.MAX_EPISODES_TO_KEEP, Math.max(0, req.maxEpisodesToKeep()));
        }
        if (req.maxNewEpisodes() != null) {
            upd = upd.set(Podcasts.PODCASTS.MAX_NEW_EPISODES, Math.clamp(req.maxNewEpisodes(), 1, 50));
        }
        if (req.genres() != null) upd = upd.set(Podcasts.PODCASTS.GENRES_JSON, toJson(req.genres()));
        if (req.tags() != null) upd = upd.set(Podcasts.PODCASTS.TAGS_JSON, toJson(req.tags()));

        upd.where(Podcasts.PODCASTS.ID.eq(existing.getId())).execute();

        if (req.maxEpisodesToKeep() != null && req.maxEpisodesToKeep() > 0) {
            enforceRollingRetention(existing.getId(), req.maxEpisodesToKeep());
        }
        return getPodcast(principal, podcastId);
    }

    @Transactional
    public void deletePodcast(YolkPrincipal principal, String podcastId, boolean deleteFiles) {
        if (!principal.has(Permission.CAN_DELETE_BOOK) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_DELETE_BOOK permission");
        }
        PodcastsRecord pod = requireVisiblePodcast(principal, podcastId);

        // Clean up polymorphic playlist references for all episodes of this podcast
        List<String> epIds = readDsl.select(PodcastEpisodes.PODCAST_EPISODES.ID)
                .from(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .fetchInto(String.class);
        if (!epIds.isEmpty()) {
            writeDsl.deleteFrom(PlaylistItems.PLAYLIST_ITEMS)
                    .where(PlaylistItems.PLAYLIST_ITEMS.ITEM_TYPE.eq("PODCAST_EPISODE"))
                    .and(PlaylistItems.PLAYLIST_ITEMS.ITEM_ID.in(epIds))
                    .execute();
        }

        if (deleteFiles) {
            Path podDir = resolvePodcastDirectory(pod.getLibraryId(), pod.getRelPath());
            deleteRecursiveQuietly(podDir);
        }
        if (pod.getCoverPath() != null) {
            try {
                Files.deleteIfExists(podcastCoversDir().resolve(pod.getCoverPath()));
            } catch (IOException ignored) {}
        }

        writeDsl.deleteFrom(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(podcastId)).execute();
        auditService.record(AuditAction.PODCAST_DELETED, "INFO", principal, "PODCAST", podcastId, null, null,
                Map.of("title", pod.getTitle(), "deleteFiles", deleteFiles));
    }

    // ---- Feed Check + Circuit Breaker ----

    public FeedCheckResult checkFeed(YolkPrincipal principal, String podcastId) {
        PodcastsRecord pod = requireVisiblePodcast(principal, podcastId);
        return checkFeedInternal(pod);
    }

    private FeedCheckResult checkFeedInternal(PodcastsRecord pod) {
        String now = Instant.now().toString();
        PodcastRssParser.ParsedPodcastFeed feed;
        try {
            feed = fetchAndParseFeed(pod.getFeedUrl());
        } catch (Exception ex) {
            recordFeedFailureAndMaybeTripCircuitBreaker(pod, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to check RSS feed: " + ex.getMessage());
        }

        writeDsl.update(Podcasts.PODCASTS)
                .set(Podcasts.PODCASTS.LAST_EPISODE_CHECK_AT, now)
                .set(Podcasts.PODCASTS.FAILED_CHECK_COUNT, 0)
                .set(Podcasts.PODCASTS.LAST_ERROR, (String) null)
                .set(Podcasts.PODCASTS.UPDATED_AT, now)
                .where(Podcasts.PODCASTS.ID.eq(pod.getId()))
                .execute();

        List<PodcastEpisodesRecord> existing = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(pod.getId()))
                .fetch();
        Map<String, PodcastEpisodesRecord> byGuid = new HashMap<>();
        Map<String, PodcastEpisodesRecord> byUrl = new HashMap<>();
        for (var e : existing) {
            if (e.getIsDownloaded() == 1) {
                if (e.getGuid() != null) byGuid.put(e.getGuid(), e);
                if (e.getEnclosureUrl() != null) byUrl.put(PodcastRssParser.normalizeUrl(e.getEnclosureUrl()), e);
            }
        }

        int alreadyCount = 0;
        List<RemoteEpisodeView> remotes = new ArrayList<>();
        for (var ep : feed.episodes()) {
            PodcastEpisodesRecord match = byGuid.get(ep.guid());
            if (match == null && ep.enclosureUrl() != null) {
                match = byUrl.get(PodcastRssParser.normalizeUrl(ep.enclosureUrl()));
            }
            boolean downloaded = match != null;
            if (downloaded) alreadyCount++;
            remotes.add(new RemoteEpisodeView(
                    ep.guid(), ep.title(), ep.subtitle(), ep.description(),
                    ep.season(), ep.episodeNumber(), ep.episodeType(),
                    ep.pubDate(), ep.publishedAt(), ep.enclosureUrl(),
                    ep.enclosureSizeBytes(), ep.enclosureType(), ep.durationSeconds(),
                    ep.inlineChapters().size(), downloaded, match != null ? match.getId() : null
            ));
        }

        return new FeedCheckResult(pod.getId(), now, remotes.size(), alreadyCount, remotes);
    }

    private boolean recordFeedFailureAndMaybeTripCircuitBreaker(PodcastsRecord pod, String errorMsg) {
        int nextFail = (pod.getFailedCheckCount() == null ? 0 : pod.getFailedCheckCount()) + 1;
        int threshold = Math.max(1, settingsRegistry.getInt("podcasts.circuit_breaker_threshold"));
        boolean tripBreaker = nextFail >= threshold && pod.getAutoDownload() == 1;
        String now = Instant.now().toString();

        var upd = writeDsl.update(Podcasts.PODCASTS)
                .set(Podcasts.PODCASTS.FAILED_CHECK_COUNT, nextFail)
                .set(Podcasts.PODCASTS.LAST_ERROR, truncate(errorMsg, 500))
                .set(Podcasts.PODCASTS.LAST_EPISODE_CHECK_AT, now)
                .set(Podcasts.PODCASTS.UPDATED_AT, now);
        if (tripBreaker) {
            upd = upd.set(Podcasts.PODCASTS.AUTO_DOWNLOAD, 0);
        }
        upd.where(Podcasts.PODCASTS.ID.eq(pod.getId())).execute();

        if (tripBreaker) {
            log.warn("Circuit-breaker tripped for podcast '{}' ({}): {} consecutive failures -> auto_download disabled",
                    pod.getTitle(), pod.getId(), nextFail);
            notificationOutbox.enqueue(
                    NotificationEventType.RSS_FEED_DISABLED,
                    "Flux podcast désactivé : " + pod.getTitle(),
                    "Le téléchargement automatique de {{podcast}} a été désactivé après {{failures}} échecs consécutifs ({{error}}).",
                    Map.of("podcast", pod.getTitle(), "failures", nextFail, "error", truncate(errorMsg, 200))
            );
        } else {
            notificationOutbox.enqueue(
                    NotificationEventType.RSS_FEED_FAILED,
                    "Erreur flux podcast : " + pod.getTitle(),
                    "Échec de vérification #{{failures}} pour {{podcast}} : {{error}}",
                    Map.of("podcast", pod.getTitle(), "failures", nextFail, "error", truncate(errorMsg, 200))
            );
        }
        return tripBreaker;
    }

    // ---- Serialized Episode Downloader + FFmpeg Tagging Pipe + Rolling Retention ----

    public DownloadBatchResult downloadEpisodes(YolkPrincipal principal, String podcastId, List<DownloadEpisodeInput> items) {
        if (principal != null && !principal.has(Permission.CAN_EDIT_METADATA) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission to download podcast episodes");
        }
        PodcastsRecord pod = principal != null
                ? requireVisiblePodcast(principal, podcastId)
                : readDsl.selectFrom(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(podcastId)).fetchOne();
        if (pod == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast not found");

        Object lock = podcastDownloadLocks.computeIfAbsent(podcastId, k -> new Object());
        List<PodcastEpisodeView> downloaded = new ArrayList<>();
        int purged = 0;

        synchronized (lock) {
            Path podDir = resolvePodcastDirectory(pod.getLibraryId(), pod.getRelPath());
            try {
                Files.createDirectories(podDir);
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Cannot create podcast directory");
            }
            Path coverPath = resolveCoverFile(podcastId).orElse(null);

            for (DownloadEpisodeInput item : items) {
                if (item.enclosureUrl() == null || item.enclosureUrl().isBlank()) continue;
                PodcastEpisodeView epView = downloadSingleEpisode(principal, pod, podDir, coverPath, item);
                downloaded.add(epView);
            }

            if (pod.getMaxEpisodesToKeep() != null && pod.getMaxEpisodesToKeep() > 0) {
                purged = enforceRollingRetention(podcastId, pod.getMaxEpisodesToKeep());
            }
        }
        return new DownloadBatchResult(podcastId, downloaded.size(), purged, downloaded);
    }

    private PodcastEpisodeView downloadSingleEpisode(
            YolkPrincipal principal,
            PodcastsRecord pod,
            Path podDir,
            Path coverPath,
            DownloadEpisodeInput item
    ) {
        String episodeId = UUID.randomUUID().toString();
        String guid = (item.guid() != null && !item.guid().isBlank()) ? item.guid().trim() : PodcastRssParser.normalizeUrl(item.enclosureUrl());
        String ext = guessAudioExtension(item.enclosureUrl(), item.enclosureType());
        String baseName = sanitizeSegment(item.title() != null ? item.title() : "episode") + "-" + episodeId.substring(0, 6);
        Path finalFile = podDir.resolve(baseName + "." + ext).normalize();
        if (!finalFile.startsWith(podDir)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid episode filename");
        }

        // Resolve chapters (inline Podlove chapters or Podcasting 2.0 JSON chapters URL)
        List<AudioPlaybackService.AudioChapterView> chapters = item.chapters() != null
                ? new ArrayList<>(item.chapters())
                : new ArrayList<>();
        if (chapters.isEmpty() && item.chaptersJsonUrl() != null && !item.chaptersJsonUrl().isBlank()) {
            chapters.addAll(fetchPodcasting20Chapters(item.chaptersJsonUrl()));
        }

        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("yolk-pod-dl-");
            Path rawFile = tempDir.resolve("raw." + ext);
            downloadBinaryWithProgress(pod.getId(), item.title(), item.enclosureUrl(), rawFile, principal);

            // FFmpeg -c:a copy tagging pipe (title, podcast/album, author, description, date, chapters, cover) with automatic raw fallback!
            Path taggedFile = tempDir.resolve("tagged." + ext);
            boolean tagged = runFfmpegTagPipe(rawFile, taggedFile, ext, pod, item, chapters, coverPath, tempDir);
            Path sourceToInstall = tagged ? taggedFile : rawFile;
            Files.move(sourceToInstall, finalFile, StandardCopyOption.REPLACE_EXISTING);

            long fileSize = Files.size(finalFile);
            double duration = item.durationSeconds();
            var probed = audioExtractor.extractSingle(finalFile);
            if (probed.getDurationSeconds() != null && probed.getDurationSeconds() > 0) {
                duration = probed.getDurationSeconds();
            }
            if (chapters.isEmpty() && probed.getChaptersJson() != null && !"[]".equals(probed.getChaptersJson())) {
                chapters = parseChaptersJson(probed.getChaptersJson());
            }

            String now = Instant.now().toString();
            String pubIso = (item.publishedAt() != null && !item.publishedAt().isBlank()) ? item.publishedAt() : now;
            String chaptersJson = toJson(chapters);
            String audioMetaJson = toJson(Map.of(
                    "codec", probed.getCodec() == null ? ext : probed.getCodec(),
                    "bitrate", probed.getBitrate() == null ? 0 : probed.getBitrate(),
                    "ffmpegTagged", tagged
            ));

            // Upsert by (podcast_id, guid)
            PodcastEpisodesRecord existing = writeDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                    .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(pod.getId()))
                    .and(PodcastEpisodes.PODCAST_EPISODES.GUID.eq(guid))
                    .fetchOne();

            if (existing != null) {
                episodeId = existing.getId();
                writeDsl.update(PodcastEpisodes.PODCAST_EPISODES)
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_PATH, finalFile.toAbsolutePath().toString())
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_SIZE_BYTES, fileSize)
                        .set(PodcastEpisodes.PODCAST_EPISODES.DURATION_SECONDS, duration)
                        .set(PodcastEpisodes.PODCAST_EPISODES.AUDIO_META_JSON, audioMetaJson)
                        .set(PodcastEpisodes.PODCAST_EPISODES.CHAPTERS_JSON, chaptersJson)
                        .set(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED, 1)
                        .set(PodcastEpisodes.PODCAST_EPISODES.UPDATED_AT, now)
                        .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(episodeId))
                        .execute();
            } else {
                writeDsl.insertInto(PodcastEpisodes.PODCAST_EPISODES)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ID, episodeId)
                        .set(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID, pod.getId())
                        .set(PodcastEpisodes.PODCAST_EPISODES.GUID, guid)
                        .set(PodcastEpisodes.PODCAST_EPISODES.SEASON, item.season())
                        .set(PodcastEpisodes.PODCAST_EPISODES.EPISODE_NUMBER, item.episodeNumber())
                        .set(PodcastEpisodes.PODCAST_EPISODES.EPISODE_TYPE, item.episodeType() == null ? "full" : item.episodeType())
                        .set(PodcastEpisodes.PODCAST_EPISODES.TITLE, item.title() == null ? "Episode" : item.title())
                        .set(PodcastEpisodes.PODCAST_EPISODES.SUBTITLE, item.subtitle())
                        .set(PodcastEpisodes.PODCAST_EPISODES.DESCRIPTION, item.description())
                        .set(PodcastEpisodes.PODCAST_EPISODES.PUB_DATE, item.pubDate())
                        .set(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT, pubIso)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ENCLOSURE_URL, item.enclosureUrl())
                        .set(PodcastEpisodes.PODCAST_EPISODES.ENCLOSURE_SIZE_BYTES, item.enclosureSizeBytes())
                        .set(PodcastEpisodes.PODCAST_EPISODES.ENCLOSURE_TYPE, item.enclosureType() == null ? "audio/mpeg" : item.enclosureType())
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_PATH, finalFile.toAbsolutePath().toString())
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_SIZE_BYTES, fileSize)
                        .set(PodcastEpisodes.PODCAST_EPISODES.DURATION_SECONDS, duration)
                        .set(PodcastEpisodes.PODCAST_EPISODES.AUDIO_META_JSON, audioMetaJson)
                        .set(PodcastEpisodes.PODCAST_EPISODES.CHAPTERS_JSON, chaptersJson)
                        .set(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED, 1)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ADDED_AT, now)
                        .set(PodcastEpisodes.PODCAST_EPISODES.UPDATED_AT, now)
                        .execute();
            }

            auditService.record(AuditAction.PODCAST_EPISODE_DOWNLOADED, "INFO", principal, "PODCAST_EPISODE", episodeId, null, null,
                    Map.of("podcastId", pod.getId(), "title", item.title(), "ffmpegTagged", tagged));
            notificationOutbox.enqueue(
                    NotificationEventType.PODCAST_EPISODE_DOWNLOADED,
                    "Nouvel épisode : " + pod.getTitle(),
                    "Épisode « {{episode}} » téléchargé pour {{podcast}}.",
                    Map.of("podcast", pod.getTitle(), "episode", item.title() == null ? "Episode" : item.title())
            );

            PodcastEpisodesRecord rec = writeDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                    .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(episodeId)).fetchOne();
            return toEpisodeView(rec, null);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Episode download failed: " + e.getMessage());
        } finally {
            deleteRecursiveQuietly(tempDir);
        }
    }

    private boolean runFfmpegTagPipe(
            Path rawFile, Path taggedFile, String ext, PodcastsRecord pod,
            DownloadEpisodeInput item, List<AudioPlaybackService.AudioChapterView> chapters,
            Path coverPath, Path tempDir
    ) {
        try {
            Map<String, String> tags = new LinkedHashMap<>();
            if (item.title() != null && !item.title().isBlank()) tags.put("title", item.title());
            tags.put("album", pod.getTitle());
            if (pod.getAuthor() != null && !pod.getAuthor().isBlank()) {
                tags.put("artist", pod.getAuthor());
                tags.put("album_artist", pod.getAuthor());
            }
            if (item.description() != null && !item.description().isBlank()) {
                tags.put("comment", truncate(item.description(), 2000));
            }
            if (item.publishedAt() != null && item.publishedAt().length() >= 4) {
                tags.put("date", item.publishedAt().substring(0, Math.min(10, item.publishedAt().length())));
            }
            tags.put("genre", "Podcast");

            Path metaFile = tempDir.resolve("meta.txt");
            Files.writeString(metaFile, FfmpegMetadataFormatter.buildFfmetadata(tags, chapters), StandardCharsets.UTF_8);

            boolean attachCover = coverPath != null && Files.isRegularFile(coverPath)
                    && Set.of("mp3", "m4a", "m4b", "flac").contains(ext);

            List<String> cmd = new ArrayList<>();
            cmd.add("ffmpeg");
            cmd.add("-y");
            cmd.add("-hide_banner");
            cmd.add("-loglevel");
            cmd.add("error");
            cmd.add("-i");
            cmd.add(rawFile.toAbsolutePath().toString());
            cmd.add("-i");
            cmd.add(metaFile.toAbsolutePath().toString());
            if (attachCover) {
                cmd.add("-i");
                cmd.add(coverPath.toAbsolutePath().toString());
            }
            cmd.add("-map");
            cmd.add("0:a");
            if (attachCover) {
                cmd.add("-map");
                cmd.add("2:v");
            }
            cmd.add("-map_metadata");
            cmd.add("1");
            if (!chapters.isEmpty()) {
                cmd.add("-map_chapters");
                cmd.add("1");
            }
            cmd.add("-c:a");
            cmd.add("copy");
            if (attachCover) {
                cmd.add("-c:v");
                cmd.add("mjpeg");
                cmd.add("-disposition:v:0");
                cmd.add("attached_pic");
                if ("mp3".equals(ext)) {
                    cmd.add("-id3v2_version");
                    cmd.add("3");
                }
            }
            cmd.add(taggedFile.toAbsolutePath().toString());

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            proc.getInputStream().readAllBytes();
            boolean ok = proc.waitFor(2, java.util.concurrent.TimeUnit.MINUTES) && proc.exitValue() == 0 && Files.isRegularFile(taggedFile);
            return ok;
        } catch (Exception e) {
            log.warn("FFmpeg podcast tagging failed for '{}', falling back to raw file: {}", item.title(), e.getMessage());
            return false;
        }
    }

    /**
     * Rolling retention: keeps only the N most recent downloaded episodes (by published_at DESC, added_at DESC)
     * and purges older ones from disk, DB, playlist_items, and user_episode_progress.
     */
    public int enforceRollingRetention(String podcastId, int maxToKeep) {
        if (maxToKeep <= 0) return 0;
        List<PodcastEpisodesRecord> downloaded = writeDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .and(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1))
                .orderBy(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT.desc(), PodcastEpisodes.PODCAST_EPISODES.ADDED_AT.desc())
                .fetch();
        if (downloaded.size() <= maxToKeep) return 0;

        int purged = 0;
        for (int i = maxToKeep; i < downloaded.size(); i++) {
            PodcastEpisodesRecord victim = downloaded.get(i);
            deleteEpisodeInternal(victim, true);
            purged++;
        }
        return purged;
    }

    private void deleteEpisodeInternal(PodcastEpisodesRecord ep, boolean deleteDiskFile) {
        if (deleteDiskFile && ep.getFilePath() != null) {
            try {
                Files.deleteIfExists(Path.of(ep.getFilePath()));
            } catch (IOException ignored) {}
        }
        writeDsl.deleteFrom(PlaylistItems.PLAYLIST_ITEMS)
                .where(PlaylistItems.PLAYLIST_ITEMS.ITEM_TYPE.eq("PODCAST_EPISODE"))
                .and(PlaylistItems.PLAYLIST_ITEMS.ITEM_ID.eq(ep.getId()))
                .execute();
        writeDsl.deleteFrom(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID.eq(ep.getId()))
                .execute();
        writeDsl.deleteFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(ep.getId()))
                .execute();
    }

    // ---- Mutualized @Scheduled Auto-Download Cron Sweep ----

    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public void scheduledAutoDownloadSweep() {
        runAutoDownloadSweep(false);
    }

    public SweepResult runAutoDownloadSweep(boolean force) {
        List<PodcastsRecord> pods = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(Podcasts.PODCASTS.AUTO_DOWNLOAD.eq(1))
                .fetch();
        int checked = 0;
        int downloadedTotal = 0;
        int purgedTotal = 0;
        int tripped = 0;

        ZonedDateTime nowUtc = ZonedDateTime.now(ZoneOffset.UTC);

        for (PodcastsRecord pod : pods) {
            if (!force && !isCronDue(pod.getAutoDownloadCron(), pod.getLastEpisodeCheckAt(), nowUtc)) {
                continue;
            }
            checked++;
            try {
                PodcastRssParser.ParsedPodcastFeed feed = fetchAndParseFeed(pod.getFeedUrl());
                String nowIso = Instant.now().toString();
                writeDsl.update(Podcasts.PODCASTS)
                        .set(Podcasts.PODCASTS.LAST_EPISODE_CHECK_AT, nowIso)
                        .set(Podcasts.PODCASTS.FAILED_CHECK_COUNT, 0)
                        .set(Podcasts.PODCASTS.LAST_ERROR, (String) null)
                        .set(Podcasts.PODCASTS.UPDATED_AT, nowIso)
                        .where(Podcasts.PODCASTS.ID.eq(pod.getId()))
                        .execute();

                List<PodcastEpisodesRecord> existing = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                        .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(pod.getId()))
                        .and(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1))
                        .fetch();
                Set<String> seenGuids = new HashSet<>();
                Set<String> seenUrls = new HashSet<>();
                for (var e : existing) {
                    if (e.getGuid() != null) seenGuids.add(e.getGuid());
                    if (e.getEnclosureUrl() != null) seenUrls.add(PodcastRssParser.normalizeUrl(e.getEnclosureUrl()));
                }

                int cap = Math.max(1, pod.getMaxNewEpisodes() == null ? 3 : pod.getMaxNewEpisodes());
                List<DownloadEpisodeInput> toDownload = new ArrayList<>();
                for (var ep : feed.episodes()) {
                    if (toDownload.size() >= cap) break;
                    if (ep.enclosureUrl() == null || ep.enclosureUrl().isBlank()) continue;
                    if (seenGuids.contains(ep.guid()) || seenUrls.contains(PodcastRssParser.normalizeUrl(ep.enclosureUrl()))) {
                        continue;
                    }
                    toDownload.add(toDownloadInput(ep));
                }
                if (!toDownload.isEmpty()) {
                    DownloadBatchResult res = downloadEpisodes(null, pod.getId(), toDownload);
                    downloadedTotal += res.downloadedCount();
                    purgedTotal += res.purgedByRetentionCount();
                }
            } catch (Exception e) {
                log.warn("Auto-download check failed for podcast '{}': {}", pod.getTitle(), e.getMessage());
                if (recordFeedFailureAndMaybeTripCircuitBreaker(pod, e.getMessage())) {
                    tripped++;
                }
            }
        }
        return new SweepResult(checked, downloadedTotal, purgedTotal, tripped);
    }

    // ---- Quick Match Local Files, Batch Actions, ZIP & OPML Import ----

    public Map<String, Object> quickMatchLocalFiles(YolkPrincipal principal, String podcastId) {
        if (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission");
        }
        PodcastsRecord pod = requireVisiblePodcast(principal, podcastId);
        Path podDir = resolvePodcastDirectory(pod.getLibraryId(), pod.getRelPath());
        if (!Files.isDirectory(podDir)) {
            return Map.of("matched", 0, "imported", 0);
        }

        List<PodcastRssParser.ParsedEpisode> remoteEps = List.of();
        try {
            remoteEps = fetchAndParseFeed(pod.getFeedUrl()).episodes();
        } catch (Exception ignored) {}

        Set<String> knownPaths = new HashSet<>();
        for (String p : readDsl.select(PodcastEpisodes.PODCAST_EPISODES.FILE_PATH)
                .from(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .and(PodcastEpisodes.PODCAST_EPISODES.FILE_PATH.isNotNull())
                .fetchInto(String.class)) {
            knownPaths.add(Path.of(p).toAbsolutePath().normalize().toString());
        }

        int matched = 0;
        int imported = 0;
        try (var stream = Files.list(podDir)) {
            for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                String ext = extensionOf(file.getFileName().toString());
                if (!AUDIO_EXTS.contains(ext)) continue;
                String abs = file.toAbsolutePath().normalize().toString();
                if (knownPaths.contains(abs)) continue;

                String stemNorm = TextNormalizer.foldForSearch(stripExtension(file.getFileName().toString()));
                PodcastRssParser.ParsedEpisode best = null;
                for (var rem : remoteEps) {
                    String titleNorm = TextNormalizer.foldForSearch(rem.title());
                    if (!titleNorm.isBlank() && (stemNorm.contains(titleNorm) || titleNorm.contains(stemNorm))) {
                        best = rem;
                        break;
                    }
                }

                var probed = audioExtractor.extractSingle(file);
                double dur = probed.getDurationSeconds() != null ? probed.getDurationSeconds() : (best != null ? best.durationSeconds() : 0.0);
                String now = Instant.now().toString();
                String epId = UUID.randomUUID().toString();
                String guid = best != null ? best.guid() : "local:" + file.getFileName();
                String title = best != null ? best.title() : stripExtension(file.getFileName().toString());

                writeDsl.insertInto(PodcastEpisodes.PODCAST_EPISODES)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ID, epId)
                        .set(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID, podcastId)
                        .set(PodcastEpisodes.PODCAST_EPISODES.GUID, guid)
                        .set(PodcastEpisodes.PODCAST_EPISODES.TITLE, title)
                        .set(PodcastEpisodes.PODCAST_EPISODES.DESCRIPTION, best != null ? best.description() : null)
                        .set(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT, best != null ? best.publishedAt() : now)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ENCLOSURE_URL, best != null ? best.enclosureUrl() : null)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ENCLOSURE_TYPE, "audio/" + ("mp3".equals(ext) ? "mpeg" : ext))
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_PATH, abs)
                        .set(PodcastEpisodes.PODCAST_EPISODES.FILE_SIZE_BYTES, Files.size(file))
                        .set(PodcastEpisodes.PODCAST_EPISODES.DURATION_SECONDS, dur)
                        .set(PodcastEpisodes.PODCAST_EPISODES.CHAPTERS_JSON, probed.getChaptersJson() != null ? probed.getChaptersJson() : "[]")
                        .set(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED, 1)
                        .set(PodcastEpisodes.PODCAST_EPISODES.ADDED_AT, now)
                        .set(PodcastEpisodes.PODCAST_EPISODES.UPDATED_AT, now)
                        .onConflictDoNothing()
                        .execute();
                if (best != null) matched++;
                imported++;
            }
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed scanning podcast folder");
        }
        return Map.of("matched", matched, "imported", imported);
    }

    @Transactional
    public Map<String, Object> batchEpisodeAction(YolkPrincipal principal, String podcastId, BatchEpisodeActionRequest req) {
        requireVisiblePodcast(principal, podcastId);
        if (req.episodeIds() == null || req.episodeIds().isEmpty()) {
            return Map.of("affected", 0);
        }
        String action = req.action() == null ? "" : req.action().trim().toUpperCase(Locale.ROOT);
        List<PodcastEpisodesRecord> eps = writeDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .and(PodcastEpisodes.PODCAST_EPISODES.ID.in(req.episodeIds()))
                .fetch();

        int affected = 0;
        String now = Instant.now().toString();
        for (var ep : eps) {
            switch (action) {
                case "MARK_FINISHED", "MARK_UNFINISHED" -> {
                    boolean fin = "MARK_FINISHED".equals(action);
                    double dur = ep.getDurationSeconds() == null ? 0.0 : ep.getDurationSeconds();
                    writeDsl.insertInto(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID, principal.userId())
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID, ep.getId())
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.CURRENT_TIME_SECONDS, fin ? dur : 0.0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.DURATION_SECONDS, dur)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PROGRESS_PERCENT, fin ? 100.0 : 0.0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.IS_FINISHED, fin ? 1 : 0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.FINISHED_AT, fin ? now : null)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT, now)
                            .onConflict(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID, UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID)
                            .doUpdate()
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.CURRENT_TIME_SECONDS, fin ? dur : 0.0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.PROGRESS_PERCENT, fin ? 100.0 : 0.0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.IS_FINISHED, fin ? 1 : 0)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.FINISHED_AT, fin ? now : null)
                            .set(UserEpisodeProgress.USER_EPISODE_PROGRESS.UPDATED_AT, now)
                            .execute();
                    affected++;
                }
                case "DELETE_DB_ONLY", "DELETE_DISK_AND_DB" -> {
                    if (!principal.has(Permission.CAN_DELETE_BOOK) && !principal.isAdmin()) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_DELETE_BOOK permission");
                    }
                    deleteEpisodeInternal(ep, "DELETE_DISK_AND_DB".equals(action));
                    affected++;
                }
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported batch action: " + action);
            }
        }
        return Map.of("action", action, "affected", affected);
    }

    public void streamEpisodesZip(YolkPrincipal principal, String podcastId, List<String> episodeIds, HttpServletResponse resp) throws IOException {
        if (!principal.has(Permission.CAN_DOWNLOAD)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_DOWNLOAD");
        }
        PodcastsRecord pod = requireVisiblePodcast(principal, podcastId);
        var cond = PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId)
                .and(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1));
        if (episodeIds != null && !episodeIds.isEmpty()) {
            cond = cond.and(PodcastEpisodes.PODCAST_EPISODES.ID.in(episodeIds));
        }
        List<PodcastEpisodesRecord> eps = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES).where(cond).fetch();
        if (eps.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No downloaded episodes to archive");

        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType("application/zip");
        resp.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + sanitizeSegment(pod.getTitle()) + "-episodes.zip\"");

        try (ZipOutputStream zos = new ZipOutputStream(resp.getOutputStream())) {
            zos.setMethod(ZipOutputStream.STORED);
            for (var ep : eps) {
                if (ep.getFilePath() == null) continue;
                Path p = Path.of(ep.getFilePath());
                if (!Files.isRegularFile(p)) continue;
                long size = Files.size(p);
                long crc = computeCrc32(p);
                ZipEntry entry = new ZipEntry(p.getFileName().toString());
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(size);
                entry.setCompressedSize(size);
                entry.setCrc(crc);
                zos.putNextEntry(entry);
                Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }

    public Map<String, Object> importOpmlFeeds(YolkPrincipal principal, OpmlImportRequest req) {
        int added = 0;
        int skipped = 0;
        List<String> errors = new ArrayList<>();
        if (req.feedUrls() != null) {
            for (String url : req.feedUrls()) {
                try {
                    subscribe(principal, new SubscribePodcastRequest(
                            req.libraryId(), url, null, null,
                            req.autoDownload(), req.autoDownloadCron(), req.maxEpisodesToKeep(), 3, false
                    ));
                    added++;
                } catch (ResponseStatusException rse) {
                    if (rse.getStatusCode() == HttpStatus.CONFLICT) skipped++;
                    else errors.add(url + ": " + rse.getReason());
                } catch (Exception e) {
                    errors.add(url + ": " + e.getMessage());
                }
            }
        }
        return Map.of("added", added, "skipped", skipped, "errors", errors);
    }

    // ---- Helpers ----

    private SsrfGuard.Policy outboundPolicy() {
        return (allowLoopbackFeedsOverride || allowLoopbackFeedsProp || properties.ssrf().allowLinkLocalServices())
                ? SsrfGuard.Policy.LAN_LOOPBACK
                : SsrfGuard.Policy.STRICT;
    }

    private PodcastRssParser.ParsedPodcastFeed fetchAndParseFeed(String feedUrl) {
        try {
            URI uri = URI.create(feedUrl);
            ssrfGuard.validateUri(uri, outboundPolicy());
            HttpRequest httpReq = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(25))
                    .header("User-Agent", "Yolk/" + properties.version())
                    .GET().build();
            HttpResponse<byte[]> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            byte[] body = resp.body();
            if (body == null || body.length == 0 || body.length > MAX_FEED_BYTES) {
                throw new IOException("RSS feed empty or exceeds 10 MiB limit");
            }
            return rssParser.parse(body);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Feed fetch/parse failed: " + e.getMessage(), e);
        }
    }

    private void downloadBinaryWithProgress(String podcastId, String title, String url, Path target, YolkPrincipal principal) throws Exception {
        URI uri = URI.create(url.trim());
        ssrfGuard.validateUri(uri, outboundPolicy());
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "Yolk/" + properties.version())
                .GET().build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Enclosure download failed: HTTP " + resp.statusCode());
        }
        long total = resp.headers().firstValueAsLong("content-length").orElse(-1L);
        long written = 0L;
        int lastPct = -1;
        try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                written += n;
                if (total > 0) {
                    int pct = (int) Math.min(100, (written * 100) / total);
                    if (pct >= lastPct + 10 || pct == 100) {
                        lastPct = pct;
                        broadcastDownloadProgress(principal, podcastId, title, pct, written, total);
                    }
                }
            }
        }
        if (lastPct < 100) {
            broadcastDownloadProgress(principal, podcastId, title, 100, written, Math.max(written, total));
        }
    }

    private void broadcastDownloadProgress(YolkPrincipal principal, String podcastId, String title, int pct, long bytes, long total) {
        Map<String, Object> payload = Map.of(
                "podcastId", podcastId,
                "episodeTitle", title == null ? "" : title,
                "progressPercent", pct,
                "bytesDownloaded", bytes,
                "totalBytes", total
        );
        if (principal != null) {
            eventBus.sendToUser(principal.userId(), "PODCAST_DOWNLOAD_PROGRESS", payload);
        } else {
            eventBus.sendToAdmins("PODCAST_DOWNLOAD_PROGRESS", payload);
        }
    }

    private String downloadPodcastCover(String podcastId, String imageUrl) {
        try {
            URI uri = URI.create(imageUrl.trim());
            ssrfGuard.validateUri(uri, outboundPolicy());
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Yolk/" + properties.version())
                    .GET().build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null
                    && resp.body().length > 64 && resp.body().length <= MAX_COVER_BYTES) {
                Path dir = podcastCoversDir();
                Files.createDirectories(dir);
                String name = podcastId + ".jpg";
                Files.write(dir.resolve(name), resp.body());
                return name;
            }
        } catch (Exception e) {
            log.debug("Could not download podcast cover {}: {}", imageUrl, e.getMessage());
        }
        return null;
    }

    private List<AudioPlaybackService.AudioChapterView> fetchPodcasting20Chapters(String url) {
        try {
            URI uri = URI.create(url.trim());
            ssrfGuard.validateUri(uri, outboundPolicy());
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Yolk/" + properties.version())
                    .GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return List.of();
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode arr = root.path("chapters");
            if (!arr.isArray()) return List.of();
            List<Double> starts = new ArrayList<>();
            List<String> titles = new ArrayList<>();
            for (JsonNode n : arr) {
                starts.add(n.path("startTime").asDouble(0.0));
                titles.add(n.path("title").asText("Chapter " + (starts.size())));
            }
            List<AudioPlaybackService.AudioChapterView> out = new ArrayList<>();
            for (int i = 0; i < starts.size(); i++) {
                double st = starts.get(i);
                double en = (i + 1 < starts.size()) ? Math.max(st, starts.get(i + 1)) : st + 60.0;
                out.add(new AudioPlaybackService.AudioChapterView(i, st, en, titles.get(i), false));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private String resolveOrCreatePodcastLibrary(String requestedId) {
        if (requestedId != null && !requestedId.isBlank()) {
            libraryService.findRecord(requestedId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found"));
            return requestedId;
        }
        String existingPodLib = readDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.MEDIA_TYPE.eq("PODCAST"))
                .limit(1)
                .fetchOneInto(String.class);
        if (existingPodLib != null) return existingPodLib;

        Path defaultDir = Path.of(properties.librariesDir()).toAbsolutePath().normalize().resolve("podcasts");
        try {
            Files.createDirectories(defaultDir);
        } catch (IOException ignored) {}
        var created = libraryService.create(new LibraryService.CreateLibraryInput(
                "Podcasts", "PODCAST", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                null, null, null,
                List.of(new LibraryService.CreateRootInput(defaultDir.toString(), "AUDIOBOOK", true)),
                null
        ));
        return created.id();
    }

    private Path resolvePodcastDirectory(String libraryId, String relPath) {
        String rootStr = readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                .from(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(libraryId))
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc())
                .limit(1)
                .fetchOneInto(String.class);
        Path base = rootStr != null
                ? Path.of(rootStr).toAbsolutePath().normalize()
                : Path.of(properties.librariesDir()).toAbsolutePath().normalize().resolve("podcasts");
        Path dir = base.resolve(relPath).normalize();
        if (!dir.startsWith(base)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Podcast path outside library root");
        }
        return dir;
    }

    private Path podcastCoversDir() {
        return properties.configPath().resolve("covers/podcasts").toAbsolutePath().normalize();
    }

    private PodcastsRecord requireVisiblePodcast(YolkPrincipal principal, String podcastId) {
        PodcastsRecord pod = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(Podcasts.PODCASTS.ID.eq(podcastId)).fetchOne();
        if (pod == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast not found");
        }
        if (!principal.isAdmin()) {
            Set<String> accessible = libraryService.resolveAccessibleLibraryIds(principal);
            if (!accessible.contains(pod.getLibraryId())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast not found");
            }
        }
        return pod;
    }

    private static boolean isCronDue(String cron5, String lastCheckIso, ZonedDateTime nowUtc) {
        if (lastCheckIso == null || lastCheckIso.isBlank()) return true;
        try {
            CronExpression expr = CronExpression.parse("0 " + cron5.trim());
            ZonedDateTime last = Instant.parse(lastCheckIso).atZone(ZoneOffset.UTC);
            ZonedDateTime next = expr.next(last);
            return next != null && !next.isAfter(nowUtc);
        } catch (Exception e) {
            return false;
        }
    }

    private static void validateFiveFieldCron(String cron5) {
        try {
            CronExpression.parse("0 " + cron5.trim());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid 5-field cron expression: " + cron5);
        }
    }

    private DownloadEpisodeInput toDownloadInput(PodcastRssParser.ParsedEpisode ep) {
        return new DownloadEpisodeInput(
                ep.guid(), ep.title(), ep.subtitle(), ep.description(),
                ep.season(), ep.episodeNumber(), ep.episodeType(),
                ep.pubDate(), ep.publishedAt(), ep.enclosureUrl(),
                ep.enclosureSizeBytes(), ep.enclosureType(), ep.durationSeconds(),
                ep.chaptersJsonUrl(), ep.inlineChapters()
        );
    }

    private PodcastSummaryView toSummaryView(PodcastsRecord r, int downloadedCount) {
        String coverUrl = r.getCoverPath() != null ? "/api/v1/podcasts/" + r.getId() + "/cover" : r.getImageUrl();
        return new PodcastSummaryView(
                r.getId(), r.getLibraryId(), r.getTitle(), r.getAuthor(), r.getDescription(),
                r.getFeedUrl(), coverUrl, r.getItunesId(), r.getLanguage(), r.getPodcastType(),
                r.getExplicit() == 1, r.getAutoDownload() == 1, r.getAutoDownloadCron(),
                r.getMaxEpisodesToKeep(), r.getMaxNewEpisodes(), r.getLastEpisodeCheckAt(),
                r.getFailedCheckCount(), r.getLastError(),
                parseStringList(r.getGenresJson()), parseStringList(r.getTagsJson()),
                downloadedCount, r.getAddedAt()
        );
    }

    private PodcastEpisodeView toEpisodeView(PodcastEpisodesRecord e, EpisodeProgressView prog) {
        String streamUrl = e.getIsDownloaded() == 1 ? "/api/v1/audio/episodes/" + e.getId() + "/stream" : null;
        return new PodcastEpisodeView(
                e.getId(), e.getPodcastId(), e.getGuid(), e.getSeason(), e.getEpisodeNumber(),
                e.getEpisodeType(), e.getTitle(), e.getSubtitle(), e.getDescription(),
                e.getPubDate(), e.getPublishedAt(), e.getEnclosureUrl(),
                e.getEnclosureSizeBytes(), e.getEnclosureType(), e.getFileSizeBytes(),
                e.getDurationSeconds(), e.getIsDownloaded() == 1, streamUrl,
                parseChaptersJson(e.getChaptersJson()), prog
        );
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<AudioPlaybackService.AudioChapterView> parseChaptersJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String buildFtsMatchQuery(String raw) {
        String[] tokens = raw.trim().replaceAll("[\"'()*^:]", " ").split("\\s+");
        List<String> parts = new ArrayList<>();
        for (String t : tokens) {
            if (!t.isBlank()) parts.add("\"" + t + "\"*");
        }
        return String.join(" AND ", parts);
    }

    private static String guessAudioExtension(String url, String mime) {
        if (mime != null) {
            String low = mime.toLowerCase(Locale.ROOT);
            if (low.contains("mp4") || low.contains("m4a") || low.contains("aac")) return "m4a";
            if (low.contains("ogg")) return "ogg";
            if (low.contains("opus")) return "opus";
            if (low.contains("flac")) return "flac";
            if (low.contains("mpeg") || low.contains("mp3")) return "mp3";
        }
        if (url != null) {
            String clean = PodcastRssParser.normalizeUrl(url);
            for (String e : AUDIO_EXTS) {
                if (clean.endsWith("." + e)) return e;
            }
        }
        return "mp3";
    }

    private static String sanitizeSegment(String raw) {
        if (raw == null || raw.isBlank()) return "podcast";
        String cleaned = raw.replaceAll("[^a-zA-Z0-9._-]+", "_").replaceAll("^_+|_+$", "");
        if (cleaned.length() > 64) cleaned = cleaned.substring(0, 64);
        return cleaned.isBlank() ? "podcast" : cleaned;
    }

    private static String extensionOf(String name) {
        int d = name.lastIndexOf('.');
        return d > 0 ? name.substring(d + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String stripExtension(String name) {
        int d = name.lastIndexOf('.');
        return d > 0 ? name.substring(0, d) : name;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static long computeCrc32(Path path) throws IOException {
        CRC32 crc = new CRC32();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) crc.update(buf, 0, n);
        }
        return crc.getValue();
    }

    private static void deleteRecursiveQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
