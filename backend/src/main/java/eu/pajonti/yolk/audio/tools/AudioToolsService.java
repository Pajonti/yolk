package eu.pajonti.yolk.audio.tools;

import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.extractors.AudioExtractor;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.shared.TaskExecutionTracker;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * 100% FFmpeg-backed Audio Tools:
 * - Interactive Chapter Editor (HH:MM:SS >100h, shift, lock, bulk pattern 1-50, regenerate from tracks, OverDrive MediaMarkers, Audnexus 10-region lookup)
 * - Hardlink-safe (ADR-03 SAFE_COPY_ON_WRITE) Metadata, Cover & Chapter Embedder with preview & .bak rollback
 * - M4B Merger / Encoder with smart presets (auto_copy, aac_64k, aac_128k, aac_192k, opus_64k), WS progress & hot cancellation
 */
@Service
public class AudioToolsService {

    private static final Logger log = LoggerFactory.getLogger(AudioToolsService.class);

    public static final List<String> AUDNEXUS_REGIONS = List.of(
            "us", "uk", "ca", "au", "de", "fr", "it", "es", "in", "jp"
    );

    private static final Pattern AUDIBLE_BRANDING_PATTERN = Pattern.compile(
            "^(?:opening credits|end credits|closing credits|this is audible|audible.*outro|audible.*intro)$",
            Pattern.CASE_INSENSITIVE
    );

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final ReaderFileResolver fileResolver;
    private final AudioPlaybackService playbackService;
    private final AudioExtractor audioExtractor;
    private final CoverStorageService coverStorage;
    private final SsrfGuard ssrfGuard;
    private final RealtimeEventBus eventBus;
    private final TaskExecutionTracker taskTracker;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    private final ExecutorService mediaToolsExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, ActiveToolJob> activeJobs = new ConcurrentHashMap<>();
    private final Semaphore concurrencyGate;
    private volatile String audnexusBaseUrl = "https://api.audnex.us";

    public AudioToolsService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            YolkProperties properties,
            SettingsRegistry settingsRegistry,
            ReaderFileResolver fileResolver,
            AudioPlaybackService playbackService,
            AudioExtractor audioExtractor,
            CoverStorageService coverStorage,
            SsrfGuard ssrfGuard,
            RealtimeEventBus eventBus,
            TaskExecutionTracker taskTracker,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.fileResolver = fileResolver;
        this.playbackService = playbackService;
        this.audioExtractor = audioExtractor;
        this.coverStorage = coverStorage;
        this.ssrfGuard = ssrfGuard;
        this.eventBus = eventBus;
        this.taskTracker = taskTracker;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
        int maxJobs = Math.max(1, settingsRegistry.getInt("audio.max_concurrent_ffmpeg_jobs"));
        this.concurrencyGate = new Semaphore(maxJobs, true);
    }

    /** Package-private hook for integration testing Audnexus lookup against a local mock HTTP server. */
    void setAudnexusBaseUrlForTest(String baseUrl) {
        this.audnexusBaseUrl = baseUrl;
    }

    // ---- DTOs ----

    public record ChapterEditorItem(
            int id,
            double start,
            double end,
            String title,
            boolean locked,
            String startFormatted,
            String endFormatted
    ) {}

    public record ChapterEditorView(
            String workId,
            String mediaFileId,
            String workTitle,
            double durationSeconds,
            String asin,
            List<AudioPlaybackService.AudioTrackView> tracks,
            List<ChapterEditorItem> chapters
    ) {}

    public record ChapterInput(
            Double start,
            Double end,
            String startFormatted,
            String endFormatted,
            String title,
            boolean locked
    ) {}

    public record UpdateChaptersRequest(
            List<ChapterInput> chapters,
            Double shiftSeconds,
            String bulkPattern,
            Integer bulkStartIndex,
            Integer bulkEndIndex,
            boolean regenerateFromTracks,
            boolean reparseOverdriveMarkers
    ) {}

    public record AudnexusLookupRequest(
            String asin,
            String region,
            boolean removeAudibleBranding,
            String applyMode // PREVIEW | TITLES_ONLY | APPLY_ALL
    ) {}

    public record AudnexusLookupResponse(
            String asin,
            String region,
            boolean applied,
            String applyMode,
            int matchedCount,
            List<ChapterEditorItem> chapters
    ) {}

    public record EmbedPreviewResponse(
            String workId,
            String mediaFileId,
            String storagePolicy,
            boolean hasCover,
            String coverSlot,
            int chapterCount,
            int trackCount,
            int hardlinkedTrackCount,
            Map<String, String> tags
    ) {}

    public record EmbedRequest(
            boolean embedCover,
            boolean embedChapters,
            boolean createBackup
    ) {}

    public record EmbedResult(
            String jobId,
            String workId,
            int filesProcessed,
            int hardlinksBrokenSafely,
            boolean coverEmbedded,
            int chaptersEmbedded,
            List<String> updatedChecksums
    ) {}

    public record MergeM4bRequest(
            String preset, // auto_copy | aac_64k | aac_128k | aac_192k | opus_64k
            Integer channels,
            Integer sampleRate,
            boolean embedCover,
            boolean embedChapters,
            boolean backupOriginals,
            boolean deleteOriginals,
            boolean async
    ) {}

    public record MergeM4bResult(
            String jobId,
            String status,
            String workId,
            String mediaFileId,
            String outputFileName,
            String codecUsed,
            boolean streamCopied,
            double durationSeconds,
            long sizeBytes,
            int chaptersEmbedded,
            String backupDir
    ) {}

    public record ToolJobView(
            String jobId,
            String toolType,
            String workId,
            String status,
            int progressPercent,
            String message,
            String startedAt
    ) {}

    private static final class ActiveToolJob {
        final String jobId;
        final String toolType;
        final String workId;
        final String startedAt;
        volatile String status = "RUNNING";
        volatile int progressPercent = 0;
        volatile String message = "Starting";
        volatile Process currentProcess;
        volatile boolean cancelled = false;

        ActiveToolJob(String jobId, String toolType, String workId) {
            this.jobId = jobId;
            this.toolType = toolType;
            this.workId = workId;
            this.startedAt = Instant.now().toString();
        }
    }

    // ---- Chapter Editor ----

    public ChapterEditorView getChapters(YolkPrincipal principal, String workId) {
        fileResolver.assertWorkVisible(principal, workId);
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForRead(principal, workId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        double duration = effectiveDuration(resolved, tracks);

        List<ChapterEditorItem> chapters = playbackService.parseChapters(resolved.file().getChaptersJson())
                .stream()
                .map(c -> toEditorItem(c.id(), c.start(), c.end(), c.title(), c.locked()))
                .toList();

        String asin = readWorkIdentifier(workId, "ASIN");
        List<AudioPlaybackService.AudioTrackView> trackViews = new ArrayList<>();
        for (int i = 0; i < tracks.size(); i++) {
            var t = tracks.get(i);
            String streamUrl = tracks.size() == 1
                    ? "/api/v1/audio/stream/" + resolved.file().getId()
                    : "/api/v1/audio/stream/" + resolved.file().getId() + "/track/" + i;
            trackViews.add(new AudioPlaybackService.AudioTrackView(i, t.fileName(), t.startOffset(), t.duration(), "audio/mpeg", streamUrl));
        }

        return new ChapterEditorView(
                workId, resolved.file().getId(), resolved.work().getTitle(),
                duration, asin, trackViews, chapters
        );
    }

    public ChapterEditorView updateChapters(YolkPrincipal principal, String workId, UpdateChaptersRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForWrite(principal, workId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        double duration = effectiveDuration(resolved, tracks);

        List<AudioPlaybackService.AudioChapterView> next = new ArrayList<>();

        if (req.regenerateFromTracks()) {
            double cursor = 0.0;
            for (int i = 0; i < tracks.size(); i++) {
                var t = tracks.get(i);
                double dur = t.duration() > 0 ? t.duration() : Math.max(1.0, duration / Math.max(1, tracks.size()));
                String title = stripExtension(t.fileName());
                next.add(new AudioPlaybackService.AudioChapterView(i, cursor, cursor + dur, title, false));
                cursor += dur;
            }
        } else if (req.reparseOverdriveMarkers()) {
            next.addAll(reparseOverDriveMediaMarkers(tracks));
            if (next.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No OverDrive MediaMarkers tags found in tracks");
            }
        } else if (req.chapters() != null) {
            for (int i = 0; i < req.chapters().size(); i++) {
                ChapterInput ci = req.chapters().get(i);
                double start = ci.start() != null ? ci.start() : FfmpegMetadataFormatter.parseTimestamp(ci.startFormatted());
                double end = ci.end() != null ? ci.end()
                        : (ci.endFormatted() != null && !ci.endFormatted().isBlank()
                        ? FfmpegMetadataFormatter.parseTimestamp(ci.endFormatted()) : 0.0);
                String title = ci.title() == null || ci.title().isBlank() ? "Chapter " + (i + 1) : ci.title().trim();
                next.add(new AudioPlaybackService.AudioChapterView(i, Math.max(0.0, start), Math.max(0.0, end), title, ci.locked()));
            }
        } else {
            next.addAll(playbackService.parseChapters(resolved.file().getChaptersJson()));
        }

        // Apply shift times to unlocked chapters
        if (req.shiftSeconds() != null && Math.abs(req.shiftSeconds()) > 0.0001) {
            double shift = req.shiftSeconds();
            List<AudioPlaybackService.AudioChapterView> shifted = new ArrayList<>();
            for (AudioPlaybackService.AudioChapterView ch : next) {
                if (ch.locked()) {
                    shifted.add(ch);
                } else {
                    double ns = clamp(ch.start() + shift, 0.0, duration > 0 ? duration : Double.MAX_VALUE);
                    double ne = clamp(ch.end() + shift, ns, duration > 0 ? duration : Double.MAX_VALUE);
                    shifted.add(new AudioPlaybackService.AudioChapterView(ch.id(), ns, ne, ch.title(), false));
                }
            }
            next = shifted;
        }

        // Apply bulk pattern generator (1..50 or existing count)
        if (req.bulkPattern() != null && !req.bulkPattern().isBlank()) {
            int startIdx = req.bulkStartIndex() != null ? Math.max(1, req.bulkStartIndex()) : 1;
            int endIdx = req.bulkEndIndex() != null ? Math.min(50, Math.max(startIdx, req.bulkEndIndex())) : Math.min(50, Math.max(startIdx, next.size()));
            if (next.isEmpty()) {
                int count = endIdx - startIdx + 1;
                double step = duration > 0 ? duration / count : 60.0;
                for (int i = 0; i < count; i++) {
                    int num = startIdx + i;
                    String title = applyBulkPattern(req.bulkPattern(), num);
                    next.add(new AudioPlaybackService.AudioChapterView(i, i * step, (i + 1) * step, title, false));
                }
            } else {
                List<AudioPlaybackService.AudioChapterView> renamed = new ArrayList<>();
                for (int i = 0; i < next.size(); i++) {
                    var ch = next.get(i);
                    int num = startIdx + i;
                    if (!ch.locked() && num <= endIdx) {
                        renamed.add(new AudioPlaybackService.AudioChapterView(ch.id(), ch.start(), ch.end(), applyBulkPattern(req.bulkPattern(), num), false));
                    } else {
                        renamed.add(ch);
                    }
                }
                next = renamed;
            }
        }

        next = normalizeChapters(next, duration);
        persistChapters(resolved.file().getId(), next);

        auditService.record(AuditAction.AUDIO_CHAPTERS_UPDATED, "INFO", principal, "WORK", workId, null, null,
                Map.of("chapterCount", next.size(), "mediaFileId", resolved.file().getId()));
        return getChapters(principal, workId);
    }

    public AudnexusLookupResponse lookupAudnexusChapters(YolkPrincipal principal, String workId, AudnexusLookupRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForWrite(principal, workId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        double duration = effectiveDuration(resolved, tracks);

        String asin = (req.asin() != null && !req.asin().isBlank()) ? req.asin().trim() : readWorkIdentifier(workId, "ASIN");
        if (asin == null || asin.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ASIN is required for Audnexus chapter lookup");
        }
        String region = (req.region() == null || req.region().isBlank()) ? "us" : req.region().trim().toLowerCase(Locale.ROOT);
        if (!AUDNEXUS_REGIONS.contains(region)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported Audible region: " + region);
        }

        URI uri = URI.create(audnexusBaseUrl.replaceAll("/+$", "") + "/books/" + asin + "/chapters?region=" + region);
        if (audnexusBaseUrl.startsWith("https://api.audnex.us")) {
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
        }

        String raw;
        try {
            raw = restClient.get()
                    .uri(uri)
                    .header("User-Agent", "Yolk/" + properties.version())
                    .retrieve()
                    .body(String.class);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Audnexus lookup failed: " + e.getMessage());
        }

        List<AudioPlaybackService.AudioChapterView> fetched = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode arr = root.path("chapters");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String title = n.path("title").asText("").trim();
                    if (req.removeAudibleBranding() && AUDIBLE_BRANDING_PATTERN.matcher(title).matches()) {
                        continue;
                    }
                    double startSec = n.has("startOffsetSec")
                            ? n.path("startOffsetSec").asDouble(0.0)
                            : n.path("startOffsetMs").asDouble(0.0) / 1000.0;
                    double lenSec = n.has("lengthMs")
                            ? n.path("lengthMs").asDouble(0.0) / 1000.0
                            : n.path("lengthSec").asDouble(0.0);
                    fetched.add(new AudioPlaybackService.AudioChapterView(
                            fetched.size(), Math.max(0.0, startSec), Math.max(0.0, startSec + lenSec),
                            title.isBlank() ? "Chapter " + (fetched.size() + 1) : title, false
                    ));
                }
            }
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid Audnexus payload: " + e.getMessage());
        }

        String mode = req.applyMode() == null ? "PREVIEW" : req.applyMode().trim().toUpperCase(Locale.ROOT);
        boolean applied = false;
        List<AudioPlaybackService.AudioChapterView> resultChapters = fetched;

        if ("TITLES_ONLY".equals(mode)) {
            List<AudioPlaybackService.AudioChapterView> existing = playbackService.parseChapters(resolved.file().getChaptersJson());
            List<AudioPlaybackService.AudioChapterView> merged = new ArrayList<>();
            for (int i = 0; i < existing.size(); i++) {
                var cur = existing.get(i);
                if (!cur.locked() && i < fetched.size()) {
                    merged.add(new AudioPlaybackService.AudioChapterView(i, cur.start(), cur.end(), fetched.get(i).title(), false));
                } else {
                    merged.add(cur);
                }
            }
            resultChapters = normalizeChapters(merged, duration);
            persistChapters(resolved.file().getId(), resultChapters);
            applied = true;
        } else if ("APPLY_ALL".equals(mode)) {
            resultChapters = normalizeChapters(fetched, duration);
            persistChapters(resolved.file().getId(), resultChapters);
            applied = true;
        }

        if (applied) {
            auditService.record(AuditAction.AUDIO_CHAPTERS_UPDATED, "INFO", principal, "WORK", workId, null, null,
                    Map.of("source", "AUDNEXUS", "asin", asin, "region", region, "mode", mode, "count", resultChapters.size()));
        }

        List<ChapterEditorItem> items = resultChapters.stream()
                .map(c -> toEditorItem(c.id(), c.start(), c.end(), c.title(), c.locked()))
                .toList();
        return new AudnexusLookupResponse(asin, region, applied, mode, fetched.size(), items);
    }

    // ---- Embed Metadata / Cover / Chapters ----

    public EmbedPreviewResponse previewEmbed(YolkPrincipal principal, String workId) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForWrite(principal, workId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        Map<String, String> tags = collectWorkAudioTags(workId, resolved.work().getTitle());
        Optional<CoverSelection> cover = resolveAudioCoverJpeg(workId);
        List<AudioPlaybackService.AudioChapterView> chapters = playbackService.parseChapters(resolved.file().getChaptersJson());
        HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());

        int hardlinked = 0;
        for (var t : tracks) {
            if (HardlinkSafeWriter.linkCount(t.path()) > 1) {
                hardlinked++;
            }
        }

        return new EmbedPreviewResponse(
                workId, resolved.file().getId(), policy.name(),
                cover.isPresent(), cover.map(CoverSelection::slot).orElse(null),
                chapters.size(), tracks.size(), hardlinked, tags
        );
    }

    public EmbedResult embedMetadata(YolkPrincipal principal, String workId, EmbedRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForWrite(principal, workId);
        HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());
        if (policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Library storage policy is READ_ONLY");
        }

        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        Map<String, String> tags = collectWorkAudioTags(workId, resolved.work().getTitle());
        List<AudioPlaybackService.AudioChapterView> chapters = req.embedChapters()
                ? playbackService.parseChapters(resolved.file().getChaptersJson())
                : List.of();
        Optional<CoverSelection> cover = req.embedCover() ? resolveAudioCoverJpeg(workId) : Optional.empty();

        String jobId = UUID.randomUUID().toString();
        ActiveToolJob job = new ActiveToolJob(jobId, "EMBED_METADATA", workId);
        activeJobs.put(jobId, job);

        List<String> checksums = new ArrayList<>();
        int hardlinksBroken = 0;
        Path workTempDir = null;

        try {
            concurrencyGate.acquire();
            workTempDir = Files.createTempDirectory("yolk-embed-");
            Path metaFile = workTempDir.resolve("ffmetadata.txt");
            boolean embedChaptersPerFile = tracks.size() == 1 && !chapters.isEmpty();
            Files.writeString(metaFile, FfmpegMetadataFormatter.buildFfmetadata(tags, embedChaptersPerFile ? chapters : List.of()), StandardCharsets.UTF_8);

            for (int i = 0; i < tracks.size(); i++) {
                if (job.cancelled) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Embed job cancelled");
                }
                AudioPlaybackService.ResolvedTrack track = tracks.get(i);
                Path src = track.path();
                String ext = extensionOf(src.getFileName().toString());
                Path stagedOut = workTempDir.resolve("out_" + i + "." + ext);
                Path backupFile = null;

                job.progressPercent = Math.min(95, (i * 100) / Math.max(1, tracks.size()));
                job.message = "Embedding metadata into " + track.fileName() + " (" + (i + 1) + "/" + tracks.size() + ")";
                broadcastToolProgress(principal.userId(), job);

                List<String> cmd = buildEmbedFfmpegCommand(src, metaFile, cover.map(CoverSelection::path).orElse(null), stagedOut, ext, embedChaptersPerFile);
                runFfmpegJob(cmd, job);

                if (req.createBackup()) {
                    backupFile = src.resolveSibling(src.getFileName().toString() + ".bak");
                    Files.copy(src, backupFile, StandardCopyOption.REPLACE_EXISTING);
                }

                try {
                    final Path finalStaged = stagedOut;
                    HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(src, policy, tmp ->
                            Files.copy(finalStaged, tmp, StandardCopyOption.REPLACE_EXISTING));
                    if (wr.brokeHardlink()) {
                        hardlinksBroken++;
                    }
                    String sha = KoReaderPartialMd5.computeSha256(Files.readAllBytes(src));
                    checksums.add(sha);
                    if (tracks.size() == 1) {
                        updateMediaFileStats(resolved.file().getId(), workId, wr.sizeBytes(), wr.mtimeMs(), wr.inode(), sha);
                    }
                    if (backupFile != null) {
                        Files.deleteIfExists(backupFile);
                    }
                } catch (Exception writeEx) {
                    if (backupFile != null && Files.exists(backupFile)) {
                        try {
                            Files.move(backupFile, src, StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException ignored) {}
                    }
                    throw writeEx;
                }
            }

            if (tracks.size() > 1 && !checksums.isEmpty()) {
                long totalSize = 0;
                for (var t : tracks) totalSize += Files.size(t.path());
                updateMediaFileStats(resolved.file().getId(), workId, totalSize, System.currentTimeMillis(), resolved.file().getInode(), checksums.getFirst());
            }

            job.status = "COMPLETED";
            job.progressPercent = 100;
            job.message = "Embedded metadata into " + tracks.size() + " track(s)";
            broadcastToolProgress(principal.userId(), job);

            auditService.record(AuditAction.AUDIO_METADATA_EMBEDDED, "INFO", principal, "WORK", workId, null, null,
                    Map.of("filesProcessed", tracks.size(), "hardlinksBrokenSafely", hardlinksBroken,
                            "coverEmbedded", cover.isPresent(), "chaptersEmbedded", embedChaptersPerFile ? chapters.size() : 0));

            return new EmbedResult(jobId, workId, tracks.size(), hardlinksBroken, cover.isPresent(), embedChaptersPerFile ? chapters.size() : 0, checksums);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.status = "FAILED";
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Interrupted waiting for FFmpeg slot");
        } catch (ResponseStatusException e) {
            job.status = "FAILED";
            throw e;
        } catch (Exception e) {
            job.status = "FAILED";
            job.message = e.getMessage();
            broadcastToolProgress(principal.userId(), job);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "FFmpeg embed failed: " + e.getMessage());
        } finally {
            concurrencyGate.release();
            activeJobs.remove(jobId);
            deleteRecursiveQuietly(workTempDir);
        }
    }

    // ---- M4B Merger / Encoder ----

    public MergeM4bResult mergeToM4b(YolkPrincipal principal, String workId, MergeM4bRequest req) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = resolvePrimaryAudiobookForWrite(principal, workId);
        HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());
        if (policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Library storage policy is READ_ONLY");
        }

        if (req.async()) {
            String jobId = UUID.randomUUID().toString();
            ActiveToolJob job = new ActiveToolJob(jobId, "MERGE_M4B", workId);
            activeJobs.put(jobId, job);
            mediaToolsExecutor.submit(() -> {
                try {
                    executeMergeM4b(principal, workId, resolved, req, job);
                } catch (Exception e) {
                    log.error("Async M4B merge failed for work {}: {}", workId, e.getMessage(), e);
                }
            });
            return new MergeM4bResult(jobId, "RUNNING", workId, resolved.file().getId(), null, null, false, 0, 0, 0, null);
        }

        String jobId = UUID.randomUUID().toString();
        ActiveToolJob job = new ActiveToolJob(jobId, "MERGE_M4B", workId);
        activeJobs.put(jobId, job);
        return executeMergeM4b(principal, workId, resolved, req, job);
    }

    private MergeM4bResult executeMergeM4b(
            YolkPrincipal principal,
            String workId,
            ReaderFileResolver.ResolvedMediaFile resolved,
            MergeM4bRequest req,
            ActiveToolJob job
    ) {
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        if (tracks.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No audio tracks found to merge");
        }

        String preset = (req.preset() == null || req.preset().isBlank()) ? "auto_copy" : req.preset().trim().toLowerCase(Locale.ROOT);
        Map<String, String> tags = collectWorkAudioTags(workId, resolved.work().getTitle());
        List<AudioPlaybackService.AudioChapterView> chapters = req.embedChapters()
                ? playbackService.parseChapters(resolved.file().getChaptersJson())
                : List.of();
        if (req.embedChapters() && chapters.isEmpty()) {
            double cursor = 0.0;
            List<AudioPlaybackService.AudioChapterView> generated = new ArrayList<>();
            for (int i = 0; i < tracks.size(); i++) {
                var t = tracks.get(i);
                double d = t.duration() > 0 ? t.duration() : 1.0;
                generated.add(new AudioPlaybackService.AudioChapterView(i, cursor, cursor + d, stripExtension(t.fileName()), false));
                cursor += d;
            }
            chapters = generated;
        }
        Optional<CoverSelection> cover = req.embedCover() ? resolveAudioCoverJpeg(workId) : Optional.empty();

        Path workDir = Files.isDirectory(resolved.diskPath()) ? resolved.diskPath() : resolved.diskPath().getParent();
        Path libRootPath = resolveLibraryRootPath(resolved.work().getLibraryRootId());
        String outputFileName = sanitizeFileName(resolved.work().getTitle()) + ".m4b";
        Path finalOutput = workDir.resolve(outputFileName).normalize();
        if (!finalOutput.startsWith(libRootPath)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Output path escapes library root");
        }

        Path workTempDir = null;
        try {
            concurrencyGate.acquire();
            workTempDir = Files.createTempDirectory("yolk-m4b-");

            job.progressPercent = 10;
            job.message = "Analyzing " + tracks.size() + " track(s) for M4B preset " + preset;
            broadcastToolProgress(principal.userId(), job);

            boolean allAac = tracks.stream().allMatch(t -> isAacTrack(t.path()));
            boolean streamCopy = "auto_copy".equals(preset) && allAac && req.channels() == null && req.sampleRate() == null;
            String codecUsed = streamCopy ? "copy (aac)" : switch (preset) {
                case "aac_64k" -> "aac_64k";
                case "aac_192k" -> "aac_192k";
                case "opus_64k" -> "opus_64k";
                default -> "aac_128k";
            };

            Path concatFile = workTempDir.resolve("concat.txt");
            StringBuilder concatSb = new StringBuilder();
            for (var t : tracks) {
                String escaped = t.path().toAbsolutePath().toString().replace("'", "'\\''");
                concatSb.append("file '").append(escaped).append("'\n");
            }
            Files.writeString(concatFile, concatSb.toString(), StandardCharsets.UTF_8);

            Path metaFile = workTempDir.resolve("ffmetadata.txt");
            Files.writeString(metaFile, FfmpegMetadataFormatter.buildFfmetadata(tags, chapters), StandardCharsets.UTF_8);

            Path stagedM4b = workTempDir.resolve("merged.m4b");
            List<String> cmd = new ArrayList<>();
            cmd.add("ffmpeg");
            cmd.add("-y");
            cmd.add("-hide_banner");
            cmd.add("-loglevel");
            cmd.add("warning");
            if (tracks.size() == 1) {
                cmd.add("-i");
                cmd.add(tracks.getFirst().path().toAbsolutePath().toString());
            } else {
                cmd.add("-f");
                cmd.add("concat");
                cmd.add("-safe");
                cmd.add("0");
                cmd.add("-i");
                cmd.add(concatFile.toAbsolutePath().toString());
            }
            cmd.add("-i");
            cmd.add(metaFile.toAbsolutePath().toString());
            boolean hasCover = cover.isPresent();
            if (hasCover) {
                cmd.add("-i");
                cmd.add(cover.get().path().toAbsolutePath().toString());
            }
            cmd.add("-map");
            cmd.add("0:a");
            if (hasCover) {
                cmd.add("-map");
                cmd.add("2:v");
            }
            cmd.add("-map_metadata");
            cmd.add("1");
            cmd.add("-map_chapters");
            cmd.add("1");

            if (streamCopy) {
                cmd.add("-c:a");
                cmd.add("copy");
            } else if ("opus_64k".equals(preset)) {
                cmd.add("-c:a");
                cmd.add("libopus");
                cmd.add("-b:a");
                cmd.add("64k");
                cmd.add("-strict");
                cmd.add("-2");
            } else {
                cmd.add("-c:a");
                cmd.add("aac");
                cmd.add("-b:a");
                cmd.add(switch (preset) {
                    case "aac_64k" -> "64k";
                    case "aac_192k" -> "192k";
                    default -> "128k";
                });
            }
            if (!streamCopy && req.channels() != null && (req.channels() == 1 || req.channels() == 2)) {
                cmd.add("-ac");
                cmd.add(String.valueOf(req.channels()));
            }
            if (!streamCopy && req.sampleRate() != null && req.sampleRate() >= 8000 && req.sampleRate() <= 96000) {
                cmd.add("-ar");
                cmd.add(String.valueOf(req.sampleRate()));
            }

            if (hasCover) {
                cmd.add("-c:v");
                cmd.add("mjpeg");
                cmd.add("-disposition:v:0");
                cmd.add("attached_pic");
            }
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add("-f");
            cmd.add("opus_64k".equals(preset) ? "mp4" : "ipod");
            cmd.add(stagedM4b.toAbsolutePath().toString());

            job.progressPercent = 35;
            job.message = "Encoding M4B (" + codecUsed + ")";
            broadcastToolProgress(principal.userId(), job);

            runFfmpegJob(cmd, job);

            job.progressPercent = 80;
            job.message = "Backing up originals and installing M4B";
            broadcastToolProgress(principal.userId(), job);

            String backupDirStr = null;
            if (req.backupOriginals()) {
                Path backupDir = properties.configPath().resolve("cache/audio-backups")
                        .resolve(workId + "-" + System.currentTimeMillis());
                Files.createDirectories(backupDir);
                for (var t : tracks) {
                    Files.copy(t.path(), backupDir.resolve(t.fileName()), StandardCopyOption.REPLACE_EXISTING);
                }
                backupDirStr = backupDir.toString();
            }

            HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());
            HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(finalOutput, policy, tmp ->
                    Files.copy(stagedM4b, tmp, StandardCopyOption.REPLACE_EXISTING));

            if (req.deleteOriginals()) {
                for (var t : tracks) {
                    if (!t.path().toAbsolutePath().normalize().equals(finalOutput)) {
                        Files.deleteIfExists(t.path());
                    }
                }
            }

            // Re-probe final M4B to update media_files atomically
            ExtractedMetadata probed = audioExtractor.extractSingle(finalOutput);
            String relPath = libRootPath.relativize(finalOutput).toString().replace('\\', '/');
            String sha = KoReaderPartialMd5.computeSha256(Files.readAllBytes(finalOutput));
            String now = Instant.now().toString();

            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED, 0)
                    .set(MediaFiles.MEDIA_FILES.FILE_TYPE, "M4B")
                    .set(MediaFiles.MEDIA_FILES.EXTENSION, "m4b")
                    .set(MediaFiles.MEDIA_FILES.REL_PATH, relPath)
                    .set(MediaFiles.MEDIA_FILES.FILE_NAME, outputFileName)
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                    .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                    .set(MediaFiles.MEDIA_FILES.DURATION_SECONDS, probed.getDurationSeconds())
                    .set(MediaFiles.MEDIA_FILES.BITRATE, probed.getBitrate())
                    .set(MediaFiles.MEDIA_FILES.SAMPLE_RATE, probed.getSampleRate())
                    .set(MediaFiles.MEDIA_FILES.CHANNELS, probed.getChannels())
                    .set(MediaFiles.MEDIA_FILES.CODEC, probed.getCodec() != null ? probed.getCodec() : "aac")
                    .set(MediaFiles.MEDIA_FILES.CHAPTER_COUNT, probed.getChapterCount())
                    .set(MediaFiles.MEDIA_FILES.CHAPTERS_JSON, probed.getChaptersJson() != null ? probed.getChaptersJson() : "[]")
                    .set(MediaFiles.MEDIA_FILES.AUDIO_TRACKS_JSON, probed.getAudioTracksJson() != null ? probed.getAudioTracksJson() : "[]")
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(resolved.file().getId()))
                    .execute();

            upsertChecksum(resolved.file().getId(), workId, sha, now);

            job.status = "COMPLETED";
            job.progressPercent = 100;
            job.message = "Merged into " + outputFileName;
            broadcastToolProgress(principal.userId(), job);

            auditService.record(AuditAction.AUDIO_M4B_MERGED, "INFO", principal, "WORK", workId, null, null,
                    Map.of("outputFileName", outputFileName, "codecUsed", codecUsed,
                            "tracksMerged", tracks.size(), "chaptersEmbedded", probed.getChapterCount()));

            return new MergeM4bResult(
                    job.jobId, "COMPLETED", workId, resolved.file().getId(),
                    outputFileName, codecUsed, streamCopy,
                    probed.getDurationSeconds() == null ? 0.0 : probed.getDurationSeconds(),
                    wr.sizeBytes(), probed.getChapterCount(), backupDirStr
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.status = "FAILED";
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Interrupted waiting for FFmpeg slot");
        } catch (ResponseStatusException e) {
            job.status = "FAILED";
            throw e;
        } catch (Exception e) {
            job.status = "FAILED";
            job.message = e.getMessage();
            broadcastToolProgress(principal.userId(), job);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "FFmpeg M4B merge failed: " + e.getMessage());
        } finally {
            concurrencyGate.release();
            activeJobs.remove(job.jobId);
            deleteRecursiveQuietly(workTempDir);
        }
    }

    public List<ToolJobView> listActiveJobs() {
        return activeJobs.values().stream()
                .map(j -> new ToolJobView(j.jobId, j.toolType, j.workId, j.status, j.progressPercent, j.message, j.startedAt))
                .toList();
    }

    public boolean cancelJob(String jobId) {
        ActiveToolJob job = activeJobs.get(jobId);
        if (job == null) return false;
        job.cancelled = true;
        job.status = "CANCELLED";
        Process p = job.currentProcess;
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
        }
        return true;
    }

    // ---- Internal Helpers ----

    private List<String> buildEmbedFfmpegCommand(Path input, Path metaFile, Path coverJpeg, Path output, String ext, boolean includeChapters) {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("warning");
        cmd.add("-i");
        cmd.add(input.toAbsolutePath().toString());
        cmd.add("-i");
        cmd.add(metaFile.toAbsolutePath().toString());

        boolean attachCover = coverJpeg != null && Files.isRegularFile(coverJpeg)
                && Set.of("mp3", "m4b", "m4a", "mp4", "flac").contains(ext);
        if (attachCover) {
            cmd.add("-i");
            cmd.add(coverJpeg.toAbsolutePath().toString());
        }

        cmd.add("-map");
        cmd.add("0:a");
        if (attachCover) {
            cmd.add("-map");
            cmd.add("2:v");
        }
        cmd.add("-map_metadata");
        cmd.add("1");
        if (includeChapters) {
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
        if ("m4b".equals(ext) || "m4a".equals(ext)) {
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add("-f");
            cmd.add("ipod");
        }
        cmd.add(output.toAbsolutePath().toString());
        return cmd;
    }

    private void runFfmpegJob(List<String> cmd, ActiveToolJob job) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        job.currentProcess = proc;
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = proc.waitFor(30, TimeUnit.MINUTES);
        if (!finished) {
            proc.destroyForcibly();
            throw new IOException("FFmpeg timed out after 30 minutes");
        }
        if (job.cancelled) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Job cancelled");
        }
        if (proc.exitValue() != 0) {
            throw new IOException("FFmpeg exited with code " + proc.exitValue() + ": " + output.trim());
        }
    }

    private boolean isAacTrack(Path file) {
        try {
            Process p = new ProcessBuilder(
                    "ffprobe", "-v", "error", "-select_streams", "a:0",
                    "-show_entries", "stream=codec_name", "-of", "default=noprint_wrappers=1:nokey=1",
                    file.toAbsolutePath().toString()
            ).start();
            String codec = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor(15, TimeUnit.SECONDS);
            return "aac".equalsIgnoreCase(codec);
        } catch (Exception e) {
            return false;
        }
    }

    private List<AudioPlaybackService.AudioChapterView> reparseOverDriveMediaMarkers(List<AudioPlaybackService.ResolvedTrack> tracks) {
        List<AudioPlaybackService.AudioChapterView> out = new ArrayList<>();
        double offset = 0.0;
        for (var t : tracks) {
            try {
                Process p = new ProcessBuilder(
                        "ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", t.path().toAbsolutePath().toString()
                ).start();
                String json = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor(15, TimeUnit.SECONDS);
                JsonNode root = objectMapper.readTree(json);
                JsonNode tags = root.path("format").path("tags");
                double dur = root.path("format").path("duration").asDouble(t.duration());
                String xml = null;
                if (tags.isObject()) {
                    for (var e : tags.properties()) {
                        if ("overdrive mediamarkers".equalsIgnoreCase(e.getKey())) {
                            xml = e.getValue().asText();
                            break;
                        }
                    }
                }
                if (xml != null && !xml.isBlank()) {
                    Document doc = XmlSafeParser.parseBytes(xml.getBytes(StandardCharsets.UTF_8));
                    NodeList markers = doc.getElementsByTagName("Marker");
                    List<Double> starts = new ArrayList<>();
                    List<String> names = new ArrayList<>();
                    for (int i = 0; i < markers.getLength(); i++) {
                        if (!(markers.item(i) instanceof Element el)) continue;
                        var nNodes = el.getElementsByTagName("Name");
                        var tNodes = el.getElementsByTagName("Time");
                        if (nNodes.getLength() > 0 && tNodes.getLength() > 0) {
                            names.add(nNodes.item(0).getTextContent().trim());
                            starts.add(offset + FfmpegMetadataFormatter.parseTimestamp(tNodes.item(0).getTextContent().trim()));
                        }
                    }
                    for (int i = 0; i < starts.size(); i++) {
                        double st = starts.get(i);
                        double en = (i + 1 < starts.size()) ? starts.get(i + 1) : (offset + dur);
                        out.add(new AudioPlaybackService.AudioChapterView(out.size(), st, Math.max(st, en), names.get(i), false));
                    }
                }
                offset += dur;
            } catch (Exception e) {
                log.debug("OverDrive markers re-parse warning for {}: {}", t.fileName(), e.getMessage());
            }
        }
        return out;
    }

    private Map<String, String> collectWorkAudioTags(String workId, String fallbackTitle) {
        Map<String, String> tags = new LinkedHashMap<>();
        var work = readDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (work != null) {
            putIfPresent(tags, "title", work.getTitle());
            putIfPresent(tags, "album", work.getTitle());
            putIfPresent(tags, "subtitle", work.getSubtitle());
            putIfPresent(tags, "description", work.getDescription());
            putIfPresent(tags, "comment", work.getDescription());
            putIfPresent(tags, "date", work.getPublishedDate());
            putIfPresent(tags, "language", work.getLanguage());
        } else {
            putIfPresent(tags, "title", fallbackTitle);
            putIfPresent(tags, "album", fallbackTitle);
        }

        List<String> authors = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR"))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);
        if (!authors.isEmpty()) {
            String joined = String.join(", ", authors);
            tags.put("artist", joined);
            tags.put("album_artist", joined);
        }

        List<String> narrators = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("NARRATOR"))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);
        if (!narrators.isEmpty()) {
            tags.put("composer", String.join(", ", narrators));
        }

        var seriesRow = readDsl.select(Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_STR)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .limit(1)
                .fetchOne();
        if (seriesRow != null) {
            putIfPresent(tags, "series", seriesRow.value1());
            putIfPresent(tags, "series-part", seriesRow.value2());
        }

        List<String> genres = readDsl.select(Taxonomies.TAXONOMIES.NAME)
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(workId))
                .and(Taxonomies.TAXONOMIES.KIND.in("GENRE", "CATEGORY", "TAG"))
                .fetchInto(String.class);
        if (!genres.isEmpty()) {
            tags.put("genre", String.join(", ", genres));
        }

        var edition = readDsl.selectFrom(Editions.EDITIONS)
                .where(Editions.EDITIONS.WORK_ID.eq(workId))
                .orderBy(Editions.EDITIONS.IS_PRIMARY.desc())
                .limit(1)
                .fetchOne();
        if (edition != null) {
            putIfPresent(tags, "publisher", edition.getPublisher());
            putIfPresent(tags, "asin", edition.getAsin());
            putIfPresent(tags, "isbn", edition.getIsbn13() != null ? edition.getIsbn13() : edition.getIsbn10());
        }
        if (!tags.containsKey("asin")) {
            putIfPresent(tags, "asin", readWorkIdentifier(workId, "ASIN"));
        }
        return tags;
    }

    private record CoverSelection(Path path, String slot) {}

    private Optional<CoverSelection> resolveAudioCoverJpeg(String workId) {
        return coverStorage.resolveCoverVariant(workId, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.OG)
                .map(p -> new CoverSelection(p, "audio"))
                .or(() -> coverStorage.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.OG)
                        .map(p -> new CoverSelection(p, "book")));
    }

    private String readWorkIdentifier(String workId, String type) {
        String idVal = readDsl.select(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.equalIgnoreCase(type))
                .limit(1)
                .fetchOneInto(String.class);
        if (idVal != null && !idVal.isBlank()) return idVal;
        if ("ASIN".equals(type)) {
            return readDsl.select(Editions.EDITIONS.ASIN)
                    .from(Editions.EDITIONS)
                    .where(Editions.EDITIONS.WORK_ID.eq(workId))
                    .and(Editions.EDITIONS.ASIN.isNotNull())
                    .limit(1)
                    .fetchOneInto(String.class);
        }
        return null;
    }

    private ReaderFileResolver.ResolvedMediaFile resolvePrimaryAudiobookForRead(YolkPrincipal principal, String workId) {
        String mfId = findPrimaryAudiobookFileId(workId);
        return fileResolver.resolveForListen(principal, mfId);
    }

    private ReaderFileResolver.ResolvedMediaFile resolvePrimaryAudiobookForWrite(YolkPrincipal principal, String workId) {
        String mfId = findPrimaryAudiobookFileId(workId);
        return fileResolver.resolveForWrite(principal, mfId);
    }

    private String findPrimaryAudiobookFileId(String workId) {
        String mfId = readDsl.select(MediaFiles.MEDIA_FILES.ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .limit(1)
                .fetchOneInto(String.class);
        if (mfId == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No audiobook file attached to this work");
        }
        return mfId;
    }

    private Path resolveLibraryRootPath(String libraryRootId) {
        String p = readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                .from(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(libraryRootId))
                .fetchOneInto(String.class);
        if (p == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library root not found");
        return Path.of(p).toAbsolutePath().normalize();
    }

    private void persistChapters(String mediaFileId, List<AudioPlaybackService.AudioChapterView> chapters) {
        try {
            String json = objectMapper.writeValueAsString(chapters);
            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.CHAPTERS_JSON, json)
                    .set(MediaFiles.MEDIA_FILES.CHAPTER_COUNT, chapters.size())
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, Instant.now().toString())
                    .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                    .execute();
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to serialize chapters");
        }
    }

    private void updateMediaFileStats(String mediaFileId, String workId, long size, long mtimeMs, Long inode, String sha256) {
        String now = Instant.now().toString();
        writeDsl.update(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, size)
                .set(MediaFiles.MEDIA_FILES.MTIME_MS, mtimeMs)
                .set(MediaFiles.MEDIA_FILES.INODE, inode)
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .execute();
        upsertChecksum(mediaFileId, workId, sha256, now);
    }

    private void upsertChecksum(String mediaFileId, String workId, String sha256, String now) {
        if (sha256 == null) return;
        writeDsl.deleteFrom(FileChecksums.FILE_CHECKSUMS)
                .where(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId))
                .and(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq("SHA256"))
                .execute();
        writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, mediaFileId)
                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, workId)
                .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, "SHA256")
                .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, sha256)
                .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, now)
                .execute();
    }

    private List<AudioPlaybackService.AudioChapterView> normalizeChapters(
            List<AudioPlaybackService.AudioChapterView> input, double totalDuration
    ) {
        List<AudioPlaybackService.AudioChapterView> sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingDouble(AudioPlaybackService.AudioChapterView::start));
        List<AudioPlaybackService.AudioChapterView> out = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            var cur = sorted.get(i);
            double start = Math.max(0.0, cur.start());
            double end = cur.end();
            if (end <= start) {
                end = (i + 1 < sorted.size()) ? Math.max(start, sorted.get(i + 1).start())
                        : (totalDuration > start ? totalDuration : start + 1.0);
            }
            if (totalDuration > 0 && end > totalDuration) {
                end = totalDuration;
            }
            out.add(new AudioPlaybackService.AudioChapterView(i, start, Math.max(start, end), cur.title(), cur.locked()));
        }
        return out;
    }

    private ChapterEditorItem toEditorItem(int id, double start, double end, String title, boolean locked) {
        return new ChapterEditorItem(
                id, start, end, title, locked,
                FfmpegMetadataFormatter.formatTimestamp(start),
                FfmpegMetadataFormatter.formatTimestamp(end)
        );
    }

    private double effectiveDuration(ReaderFileResolver.ResolvedMediaFile resolved, List<AudioPlaybackService.ResolvedTrack> tracks) {
        if (resolved.file().getDurationSeconds() != null && resolved.file().getDurationSeconds() > 0) {
            return resolved.file().getDurationSeconds();
        }
        return tracks.stream().mapToDouble(AudioPlaybackService.ResolvedTrack::duration).sum();
    }

    private String applyBulkPattern(String pattern, int num) {
        if (pattern.contains("{01}")) {
            return pattern.replace("{01}", String.format(Locale.ROOT, "%02d", num));
        }
        if (pattern.contains("{n}")) {
            return pattern.replace("{n}", String.valueOf(num));
        }
        return pattern.trim() + " " + String.format(Locale.ROOT, "%02d", num);
    }

    private void broadcastToolProgress(String userId, ActiveToolJob job) {
        eventBus.sendToUser(userId, "AUDIO_TOOL_PROGRESS", Map.of(
                "jobId", job.jobId,
                "toolType", job.toolType,
                "workId", job.workId,
                "status", job.status,
                "progressPercent", job.progressPercent,
                "message", job.message == null ? "" : job.message
        ));
    }

    private static void putIfPresent(Map<String, String> map, String key, String val) {
        if (val != null && !val.isBlank()) map.put(key, val.trim());
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "mp3";
    }

    private static String sanitizeFileName(String title) {
        if (title == null || title.isBlank()) return "audiobook";
        String cleaned = title.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return cleaned.isBlank() ? "audiobook" : cleaned;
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
