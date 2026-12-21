package eu.pajonti.yolk.pipelines;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.drop.DropFinalizedEvent;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.ConversionJobs;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.ConversionJobsRecord;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Calibre CLI & Archive Conversion Pipeline Engine (REQ-03-03, REQ-03-06):
 * - 33 formats via isolated ProcessBuilder subprocesses (ebook-convert, ebook-polish, ebook-meta, kepubify, bsdtar/7zz)
 * - Persistent SQLite job queue (conversion_jobs) with batch Convert Library, bounded concurrency, live WS progress & cancellation
 * - Polish (-c -o -U) & Embed Metadata strictly guarded by ADR-03 SAFE_COPY_ON_WRITE + file_checksums history preservation
 * - Decoupled DropFinalizedEvent listener for Auto-Convert and Auto-Fixer on ingest.
 */
@Service
public class CalibrePipelineService {

    private static final Logger log = LoggerFactory.getLogger(CalibrePipelineService.class);

    public static final List<String> SUPPORTED_FORMATS = List.of(
            "EPUB", "KEPUB", "AZW3", "AZW", "MOBI", "PDF", "FB2", "DOCX", "RTF", "TXT",
            "HTML", "HTMLZ", "LIT", "LRF", "PDB", "PML", "RB", "SNB", "TCR", "ODT",
            "CBZ", "CBR", "CB7", "CBC", "CHM", "DJVU", "PRC", "TXTZ", "KFX", "ZIP",
            "MARKDOWN", "EPUB2", "EPUB3"
    );

    public static final Set<String> SUPPORTED_TARGET_FORMATS = Set.of(
            "EPUB", "KEPUB", "AZW3", "MOBI", "PDF", "FB2", "DOCX", "RTF", "TXT", "HTMLZ", "LRF", "PDB", "PML", "SNB", "TXTZ", "CBZ", "ZIP"
    );

    public record CapabilitiesView(
            boolean enabled,
            boolean ebookConvertAvailable,
            boolean ebookPolishAvailable,
            boolean ebookMetaAvailable,
            boolean kepubifyAvailable,
            boolean bsdtarAvailable,
            boolean sevenZipAvailable,
            int maxConcurrent,
            List<String> supportedFormats,
            List<String> targetFormats
    ) {}

    public record ConversionJobView(
            String id,
            String batchId,
            String jobType,
            String workId,
            String workTitle,
            String mediaFileId,
            String sourceFormat,
            String targetFormat,
            String status,
            int progressPercent,
            String outputMediaFileId,
            String outputPath,
            String backupPath,
            String logOutput,
            String errorMessage,
            String startedAt,
            String finishedAt,
            String createdAt
    ) {}

    public record ConvertRequest(
            String mediaFileId,
            String targetFormat,
            Boolean keepBackup,
            Boolean waitForCompletion,
            Map<String, String> extraArgs
    ) {}

    public record ConvertLibraryRequest(
            String libraryId,
            List<String> sourceFormats,
            String targetFormat,
            Boolean skipIfTargetExists,
            Boolean keepBackup
    ) {}

    public record ConvertLibraryResult(
            String batchId,
            String libraryId,
            String targetFormat,
            int queuedCount,
            int skippedCount,
            List<String> jobIds
    ) {}

    public record PolishRequest(
            String mediaFileId,
            Boolean compressImages,
            Boolean subsetFonts,
            Boolean upgradeBook,
            Boolean embedMetadata,
            Boolean embedCover,
            Boolean keepBackup,
            Boolean waitForCompletion
    ) {}

    public record CbrToCbzRequest(
            String mediaFileId,
            Boolean deleteOriginal,
            Boolean keepBackup,
            Boolean waitForCompletion
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ReaderFileResolver fileResolver;
    private final CatalogSecurityScope securityScope;
    private final CoverStorageService coverStorage;
    private final KindleEpubFixerService epubFixer;
    private final SettingsRegistry settings;
    private final YolkProperties properties;
    private final RealtimeEventBus eventBus;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<String, Process> activeProcesses = new ConcurrentHashMap<>();
    private final Set<String> cancelledJobIds = ConcurrentHashMap.newKeySet();
    private volatile Semaphore concurrencyGuard = new Semaphore(2);
    private volatile int configuredConcurrency = 2;

    public CalibrePipelineService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ReaderFileResolver fileResolver,
            CatalogSecurityScope securityScope,
            CoverStorageService coverStorage,
            KindleEpubFixerService epubFixer,
            SettingsRegistry settings,
            YolkProperties properties,
            RealtimeEventBus eventBus,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.fileResolver = fileResolver;
        this.securityScope = securityScope;
        this.coverStorage = coverStorage;
        this.epubFixer = epubFixer;
        this.settings = settings;
        this.properties = properties;
        this.eventBus = eventBus;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public CapabilitiesView capabilities() {
        return new CapabilitiesView(
                settings.getBoolean("convert.enabled"),
                isExecutableAvailable(settings.getString("convert.calibre_bin")),
                isExecutableAvailable(settings.getString("convert.polish_bin")),
                isExecutableAvailable("ebook-meta"),
                isExecutableAvailable("kepubify"),
                isExecutableAvailable("bsdtar"),
                isExecutableAvailable("7zz") || isExecutableAvailable("7z"),
                settings.getInt("convert.max_concurrent"),
                SUPPORTED_FORMATS,
                SUPPORTED_TARGET_FORMATS.stream().sorted().toList()
        );
    }

    public List<ConversionJobView> listJobs(YolkPrincipal principal, String status, String batchId, int limit) {
        requireViewPermission(principal);
        int safeLimit = Math.max(1, Math.min(200, limit));
        org.jooq.Condition cond = org.jooq.impl.DSL.trueCondition();
        if (status != null && !status.isBlank()) {
            cond = cond.and(ConversionJobs.CONVERSION_JOBS.STATUS.eq(status.trim().toUpperCase(Locale.ROOT)));
        }
        if (batchId != null && !batchId.isBlank()) {
            cond = cond.and(ConversionJobs.CONVERSION_JOBS.BATCH_ID.eq(batchId.trim()));
        }
        return readDsl.select(ConversionJobs.CONVERSION_JOBS.fields())
                .select(Works.WORKS.TITLE)
                .from(ConversionJobs.CONVERSION_JOBS)
                .leftJoin(Works.WORKS).on(Works.WORKS.ID.eq(ConversionJobs.CONVERSION_JOBS.WORK_ID))
                .where(cond)
                .orderBy(ConversionJobs.CONVERSION_JOBS.CREATED_AT.desc())
                .limit(safeLimit)
                .fetch(r -> toView(r.into(ConversionJobs.CONVERSION_JOBS), r.get(Works.WORKS.TITLE)));
    }

    public ConversionJobView getJob(YolkPrincipal principal, String jobId) {
        requireViewPermission(principal);
        var rec = readDsl.selectFrom(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversion job not found");
        }
        String title = readDsl.select(Works.WORKS.TITLE).from(Works.WORKS)
                .where(Works.WORKS.ID.eq(rec.getWorkId()))
                .fetchOneInto(String.class);
        return toView(rec, title);
    }

    public ConversionJobView queueConversion(YolkPrincipal principal, ConvertRequest req, String ip, String ua) {
        requireRunPermission(principal);
        ensureEnabled();
        if (req == null || req.mediaFileId() == null || req.targetFormat() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mediaFileId and targetFormat are required");
        }
        String targetFmt = req.targetFormat().trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_TARGET_FORMATS.contains(targetFmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported target format: " + targetFmt);
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, req.mediaFileId());
        if (fileResolver.storagePolicy(resolved.library()) == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY");
        }
        String srcFmt = resolved.file().getFileType().toUpperCase(Locale.ROOT);
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("keepBackup", req.keepBackup() != null ? req.keepBackup() : settings.getBoolean("convert.keep_backup"));
        if (req.extraArgs() != null) {
            opts.put("extraArgs", req.extraArgs());
        }

        String jobId = insertJob(null, "CONVERT", resolved.work().getId(), resolved.file().getId(),
                srcFmt, targetFmt, opts, principal.userId());

        audit.record(AuditAction.CONVERSION_JOB_STARTED, "INFO", principal, "CONVERSION_JOB", jobId, ip, ua, Map.of(
                "jobType", "CONVERT",
                "workId", resolved.work().getId(),
                "sourceFormat", srcFmt,
                "targetFormat", targetFmt
        ));

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            executeJobById(jobId);
        } else {
            Thread.ofVirtual().name("yolk-conv-" + jobId.substring(0, 8)).start(() -> executeJobById(jobId));
        }
        return loadJobOnWrite(jobId);
    }

    public ConvertLibraryResult convertLibrary(YolkPrincipal principal, ConvertLibraryRequest req, String ip, String ua) {
        requireRunPermission(principal);
        ensureEnabled();
        if (req == null || req.libraryId() == null || req.targetFormat() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "libraryId and targetFormat are required");
        }
        String targetFmt = req.targetFormat().trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_TARGET_FORMATS.contains(targetFmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported target format: " + targetFmt);
        }
        LibrariesRecord lib = readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(req.libraryId()))
                .fetchOne();
        if (lib == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
        if ("READ_ONLY".equalsIgnoreCase(lib.getStoragePolicy())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY");
        }

        Set<String> srcFilter = req.sourceFormats() == null ? Set.of() : req.sourceFormats().stream()
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        boolean skipExisting = req.skipIfTargetExists() == null || req.skipIfTargetExists();
        boolean keepBackup = req.keepBackup() != null ? req.keepBackup() : settings.getBoolean("convert.keep_backup");

        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.LIBRARY_ID.eq(req.libraryId()).and(securityScope.visibleWorksCondition(principal)))
                .fetch();

        String batchId = UUID.randomUUID().toString();
        List<String> jobIds = new ArrayList<>();
        int skipped = 0;

        for (WorksRecord work : works) {
            List<MediaFilesRecord> files = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                    .fetch();
            if (files.isEmpty()) {
                skipped++;
                continue;
            }
            if (skipExisting && files.stream().anyMatch(f -> targetFmt.equalsIgnoreCase(f.getFileType()))) {
                skipped++;
                continue;
            }
            Optional<MediaFilesRecord> source = files.stream()
                    .filter(f -> !targetFmt.equalsIgnoreCase(f.getFileType()))
                    .filter(f -> srcFilter.isEmpty() || srcFilter.contains(f.getFileType().toUpperCase(Locale.ROOT)))
                    .findFirst();
            if (source.isEmpty()) {
                skipped++;
                continue;
            }
            String jid = insertJob(batchId, "CONVERT", work.getId(), source.get().getId(),
                    source.get().getFileType().toUpperCase(Locale.ROOT), targetFmt,
                    Map.of("keepBackup", keepBackup), principal.userId());
            jobIds.add(jid);
        }

        audit.record(AuditAction.CONVERSION_JOB_STARTED, "INFO", principal, "LIBRARY", req.libraryId(), ip, ua, Map.of(
                "batchId", batchId,
                "targetFormat", targetFmt,
                "queuedCount", jobIds.size(),
                "skippedCount", skipped
        ));

        for (String jid : jobIds) {
            Thread.ofVirtual().name("yolk-batch-" + jid.substring(0, 8)).start(() -> executeJobById(jid));
        }

        return new ConvertLibraryResult(batchId, req.libraryId(), targetFmt, jobIds.size(), skipped, jobIds);
    }

    public ConversionJobView polishOrEmbed(YolkPrincipal principal, PolishRequest req, String ip, String ua) {
        requireRunPermission(principal);
        ensureEnabled();
        if (req == null || req.mediaFileId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mediaFileId is required");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, req.mediaFileId());
        if (fileResolver.storagePolicy(resolved.library()) == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY");
        }
        String srcFmt = resolved.file().getFileType().toUpperCase(Locale.ROOT);
        if (!Set.of("EPUB", "KEPUB", "AZW3").contains(srcFmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Polish/Embed supports EPUB, KEPUB or AZW3 (got " + srcFmt + ")");
        }

        boolean compressImages = req.compressImages() == null || req.compressImages();
        boolean subsetFonts = req.subsetFonts() == null || req.subsetFonts();
        boolean upgradeBook = req.upgradeBook() == null || req.upgradeBook();
        boolean embedMeta = req.embedMetadata() == null || req.embedMetadata();
        boolean embedCover = req.embedCover() == null || req.embedCover();
        boolean keepBackup = req.keepBackup() != null ? req.keepBackup() : settings.getBoolean("convert.keep_backup");

        String jobType = (!compressImages && !subsetFonts && !upgradeBook && embedMeta) ? "EMBED_METADATA" : "POLISH";
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("compressImages", compressImages);
        opts.put("subsetFonts", subsetFonts);
        opts.put("upgradeBook", upgradeBook);
        opts.put("embedMetadata", embedMeta);
        opts.put("embedCover", embedCover);
        opts.put("keepBackup", keepBackup);

        String jobId = insertJob(null, jobType, resolved.work().getId(), resolved.file().getId(),
                srcFmt, srcFmt, opts, principal.userId());

        audit.record(AuditAction.CONVERSION_JOB_STARTED, "INFO", principal, "CONVERSION_JOB", jobId, ip, ua, Map.of(
                "jobType", jobType,
                "workId", resolved.work().getId(),
                "mediaFileId", resolved.file().getId()
        ));

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            executeJobById(jobId);
        } else {
            Thread.ofVirtual().name("yolk-polish-" + jobId.substring(0, 8)).start(() -> executeJobById(jobId));
        }
        return loadJobOnWrite(jobId);
    }

    public ConversionJobView queueCbrToCbz(YolkPrincipal principal, CbrToCbzRequest req, String ip, String ua) {
        requireRunPermission(principal);
        ensureEnabled();
        if (req == null || req.mediaFileId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mediaFileId is required");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, req.mediaFileId());
        if (fileResolver.storagePolicy(resolved.library()) == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY");
        }
        String srcFmt = resolved.file().getFileType().toUpperCase(Locale.ROOT);
        if (!Set.of("CBR", "CB7", "CBT").contains(srcFmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CBR->CBZ conversion requires CBR, CB7 or CBT (got " + srcFmt + ")");
        }

        Map<String, Object> opts = Map.of(
                "deleteOriginal", Boolean.TRUE.equals(req.deleteOriginal()),
                "keepBackup", req.keepBackup() != null ? req.keepBackup() : settings.getBoolean("convert.keep_backup")
        );
        String jobId = insertJob(null, "CBR_TO_CBZ", resolved.work().getId(), resolved.file().getId(),
                srcFmt, "CBZ", opts, principal.userId());

        if (Boolean.TRUE.equals(req.waitForCompletion())) {
            executeJobById(jobId);
        } else {
            Thread.ofVirtual().name("yolk-cbz-" + jobId.substring(0, 8)).start(() -> executeJobById(jobId));
        }
        return loadJobOnWrite(jobId);
    }

    public ConversionJobView cancelJob(YolkPrincipal principal, String jobId) {
        requireRunPermission(principal);
        ConversionJobsRecord existing = writeDsl.selectFrom(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .fetchOne();
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversion job not found");
        }
        cancelledJobIds.add(jobId);
        Process proc = activeProcesses.remove(jobId);
        if (proc != null && proc.isAlive()) {
            proc.destroyForcibly();
        }
        if ("PENDING".equals(existing.getStatus()) || "RUNNING".equals(existing.getStatus())) {
            String now = Instant.now().toString();
            writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                    .set(ConversionJobs.CONVERSION_JOBS.STATUS, "CANCELLED")
                    .set(ConversionJobs.CONVERSION_JOBS.FINISHED_AT, now)
                    .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                    .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                    .execute();
            broadcastProgress(jobId, existing.getWorkId(), "CANCELLED", existing.getProgressPercent(), "Cancelled by user");
        }
        return loadJobOnWrite(jobId);
    }

    /**
     * Cancel all pending/running jobs attached to a work (used during duplicate resolution & work deletion).
     */
    public int cancelJobsForWork(String workId) {
        List<String> ids = writeDsl.select(ConversionJobs.CONVERSION_JOBS.ID)
                .from(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.WORK_ID.eq(workId)
                        .and(ConversionJobs.CONVERSION_JOBS.STATUS.in("PENDING", "RUNNING")))
                .fetchInto(String.class);
        String now = Instant.now().toString();
        for (String id : ids) {
            cancelledJobIds.add(id);
            Process p = activeProcesses.remove(id);
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        if (!ids.isEmpty()) {
            writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                    .set(ConversionJobs.CONVERSION_JOBS.STATUS, "CANCELLED")
                    .set(ConversionJobs.CONVERSION_JOBS.FINISHED_AT, now)
                    .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                    .where(ConversionJobs.CONVERSION_JOBS.ID.in(ids))
                    .execute();
        }
        return ids.size();
    }

    /**
     * Auto-Convert & Auto-Fixer on Drop finalization (decoupled via Spring ApplicationEvent).
     */
    @EventListener
    public void onDropFinalized(DropFinalizedEvent event) {
        if (event == null || event.workId() == null) return;
        try {
            List<MediaFilesRecord> files = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(event.workId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                    .fetch();
            if (files.isEmpty()) return;

            if (settings.getBoolean("convert.enabled") && settings.getBoolean("convert.auto_convert_enabled")) {
                Set<String> sources = Arrays.stream(settings.getString("convert.auto_convert_source_formats").split(","))
                        .map(s -> s.trim().toUpperCase(Locale.ROOT))
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toSet());
                String targetFmt = settings.getString("convert.auto_convert_target_format").toUpperCase(Locale.ROOT);
                for (MediaFilesRecord mf : files) {
                    String fmt = mf.getFileType().toUpperCase(Locale.ROOT);
                    if (sources.contains(fmt) && !fmt.equals(targetFmt)) {
                        insertJob(null, "CONVERT", event.workId(), mf.getId(), fmt, targetFmt,
                                Map.of("keepBackup", settings.getBoolean("convert.keep_backup"), "autoIngest", true),
                                event.targetUserId());
                    }
                }
            }

            if (settings.getBoolean("fixer.auto_fix_on_ingest")) {
                for (MediaFilesRecord mf : files) {
                    if ("EPUB".equalsIgnoreCase(mf.getFileType())) {
                        insertJob(null, "EPUB_FIXER", event.workId(), mf.getId(), "EPUB", "EPUB",
                                Map.of("autoIngest", true), event.targetUserId());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Auto-pipeline listener failed for work {}: {}", event.workId(), e.getMessage());
        }
    }

    /**
     * Persistent scheduler picking up due PENDING conversion/fixer jobs (survives container restarts).
     */
    @Scheduled(fixedDelay = 3000)
    public void pollPendingJobs() {
        String now = Instant.now().toString();
        List<String> due = readDsl.select(ConversionJobs.CONVERSION_JOBS.ID)
                .from(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.STATUS.eq("PENDING")
                        .and(ConversionJobs.CONVERSION_JOBS.RUN_AFTER.le(now)))
                .orderBy(ConversionJobs.CONVERSION_JOBS.CREATED_AT.asc())
                .limit(4)
                .fetchInto(String.class);
        for (String id : due) {
            Thread.ofVirtual().name("yolk-poll-" + id.substring(0, 8)).start(() -> executeJobById(id));
        }
    }

    private void executeJobById(String jobId) {
        if (cancelledJobIds.contains(jobId)) {
            return;
        }
        String startNow = Instant.now().toString();
        int claimed = writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.STATUS, "RUNNING")
                .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, 5)
                .set(ConversionJobs.CONVERSION_JOBS.STARTED_AT, startNow)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, startNow)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId)
                        .and(ConversionJobs.CONVERSION_JOBS.STATUS.eq("PENDING")))
                .execute();
        if (claimed == 0) {
            return;
        }

        ConversionJobsRecord job = writeDsl.selectFrom(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .fetchOne();
        if (job == null) return;

        refreshSemaphoreIfNeeded();
        boolean acquired = false;
        try {
            concurrencyGuard.acquire();
            acquired = true;
            if (cancelledJobIds.contains(jobId)) {
                return;
            }
            broadcastProgress(jobId, job.getWorkId(), "RUNNING", 10, "Starting " + job.getJobType());
            Map<String, Object> opts = parseJsonMap(job.getOptionsJson());

            switch (job.getJobType()) {
                case "CONVERT" -> runConvertJob(job, opts);
                case "POLISH", "EMBED_METADATA" -> runPolishOrEmbedJob(job, opts);
                case "CBR_TO_CBZ" -> runCbrToCbzJob(job, opts);
                case "EPUB_FIXER" -> {
                    var res = epubFixer.fixMediaFileInternal(job.getMediaFileId(), null);
                    completeJob(jobId, job.getWorkId(), res.mediaFileId(), null, res.backupPath(), String.join("\n", res.notes()));
                }
                default -> failJob(jobId, job.getWorkId(), "Unknown job type: " + job.getJobType(), "");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            failJob(jobId, job.getWorkId(), "Interrupted", "");
        } catch (Exception e) {
            if (!cancelledJobIds.contains(jobId)) {
                log.warn("Pipeline job {} ({}) failed: {}", jobId, job.getJobType(), e.getMessage());
                failJob(jobId, job.getWorkId(), e.getMessage(), "");
            }
        } finally {
            activeProcesses.remove(jobId);
            if (acquired) {
                concurrencyGuard.release();
            }
        }
    }

    private void runConvertJob(ConversionJobsRecord job, Map<String, Object> opts) throws Exception {
        ResolvedFileContext ctx = resolveContext(job.getMediaFileId());
        Path src = ctx.diskPath();
        String targetFmt = job.getTargetFormat().toUpperCase(Locale.ROOT);
        String targetExt = formatExtension(targetFmt);
        String baseName = stripExtension(src.getFileName().toString());
        Path targetPath = src.getParent().resolve(baseName + targetExt).normalize();
        if (targetPath.equals(src)) {
            targetPath = src.getParent().resolve(baseName + "_converted" + targetExt).normalize();
        }
        if (!targetPath.startsWith(ctx.rootPath())) {
            throw new SecurityException("Target output path escapes library root");
        }

        Path workTmpDir = Files.createTempDirectory("yolk-conv-");
        Path tmpOut = workTmpDir.resolve("output" + targetExt);
        StringBuilder logs = new StringBuilder();
        try {
            List<String> cmd = new ArrayList<>();
            if ("KEPUB".equals(targetFmt) && "EPUB".equalsIgnoreCase(job.getSourceFormat()) && isExecutableAvailable("kepubify")) {
                cmd.add("kepubify");
                cmd.add("-o");
                cmd.add(tmpOut.toString());
                cmd.add(src.toString());
            } else {
                String calibreBin = settings.getString("convert.calibre_bin");
                cmd.add(calibreBin);
                cmd.add(src.toString());
                cmd.add(tmpOut.toString());
                Object extra = opts.get("extraArgs");
                if (extra instanceof Map<?, ?> m) {
                    for (var entry : m.entrySet()) {
                        String k = String.valueOf(entry.getKey()).trim();
                        if (k.startsWith("--") && k.matches("^--[a-zA-Z0-9_-]+$")) {
                            cmd.add(k);
                            String v = entry.getValue() == null ? "" : String.valueOf(entry.getValue()).trim();
                            if (!v.isEmpty()) {
                                cmd.add(v);
                            }
                        }
                    }
                }
            }

            runExternalProcess(job.getId(), job.getWorkId(), cmd, logs, 600);
            if (cancelledJobIds.contains(job.getId())) {
                return;
            }
            if (!Files.isRegularFile(tmpOut)) {
                throw new IOException("Conversion command completed without producing output file");
            }

            HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(
                    targetPath,
                    ctx.policy(),
                    tmp -> Files.copy(tmpOut, tmp, StandardCopyOption.REPLACE_EXISTING)
            );

            String newRelPath = ctx.rootPath().relativize(targetPath).toString().replace('\\', '/');
            String now = Instant.now().toString();
            String newFileId = upsertConvertedMediaFile(ctx.work().getId(), ctx.mediaFile().getSlot(),
                    targetFmt, targetExt, newRelPath, targetPath.getFileName().toString(), wr, now);

            ensureChecksumRecorded(newFileId, ctx.work().getId(), "KOREADER_MD5", KoReaderPartialMd5.computePartialMd5(targetPath), now);
            ensureChecksumRecorded(newFileId, ctx.work().getId(), "SHA256", KoReaderPartialMd5.computeSha256(targetPath), now);

            completeJob(job.getId(), ctx.work().getId(), newFileId, targetPath.toString(), null, logs.toString());
        } finally {
            deleteDirQuietly(workTmpDir);
        }
    }

    private void runPolishOrEmbedJob(ConversionJobsRecord job, Map<String, Object> opts) throws Exception {
        ResolvedFileContext ctx = resolveContext(job.getMediaFileId());
        if (ctx.policy() == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new IllegalStateException("Refusing to polish/embed under READ_ONLY storage policy");
        }
        Path src = ctx.diskPath();
        String now = Instant.now().toString();
        String md5Before = KoReaderPartialMd5.computePartialMd5(src);
        String shaBefore = KoReaderPartialMd5.computeSha256(src);
        ensureChecksumRecorded(ctx.mediaFile().getId(), ctx.work().getId(), "KOREADER_MD5", md5Before, now);
        ensureChecksumRecorded(ctx.mediaFile().getId(), ctx.work().getId(), "SHA256", shaBefore, now);

        String backupPathStr = null;
        if (Boolean.TRUE.equals(opts.get("keepBackup"))) {
            Path bDir = properties.backupsPath().resolve("pipelines").resolve(ctx.work().getId());
            Files.createDirectories(bDir);
            Path backupFile = bDir.resolve(src.getFileName() + "." + System.currentTimeMillis() + ".bak");
            Files.copy(src, backupFile, StandardCopyOption.REPLACE_EXISTING);
            backupPathStr = backupFile.toString();
        }

        Path workTmpDir = Files.createTempDirectory("yolk-polish-");
        String ext = formatExtension(job.getSourceFormat());
        Path workingCopy = workTmpDir.resolve("working" + ext);
        Path polishedOut = workTmpDir.resolve("polished" + ext);
        Files.copy(src, workingCopy, StandardCopyOption.REPLACE_EXISTING);
        StringBuilder logs = new StringBuilder();

        try {
            // Optional metadata embedding via ebook-meta first
            if (Boolean.TRUE.equals(opts.get("embedMetadata")) && isExecutableAvailable("ebook-meta")) {
                List<String> metaCmd = buildEbookMetaCommand(workingCopy, ctx.work(), Boolean.TRUE.equals(opts.get("embedCover")));
                runExternalProcess(job.getId(), job.getWorkId(), metaCmd, logs, 180);
            }

            Path finalArtifact = workingCopy;
            if ("POLISH".equals(job.getJobType())) {
                String polishBin = settings.getString("convert.polish_bin");
                List<String> cmd = new ArrayList<>();
                cmd.add(polishBin);
                if (Boolean.TRUE.equals(opts.get("compressImages"))) cmd.add("--compress-images");
                if (Boolean.TRUE.equals(opts.get("subsetFonts"))) cmd.add("--subset-fonts");
                if (Boolean.TRUE.equals(opts.get("upgradeBook"))) cmd.add("--upgrade-book");
                if (Boolean.TRUE.equals(opts.get("embedCover"))) {
                    coverStorage.resolveCoverVariant(ctx.work().getId(), CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.OG)
                            .ifPresent(coverPath -> {
                                cmd.add("--cover");
                                cmd.add(coverPath.toString());
                            });
                }
                cmd.add(workingCopy.toString());
                cmd.add(polishedOut.toString());
                runExternalProcess(job.getId(), job.getWorkId(), cmd, logs, 300);
                if (Files.isRegularFile(polishedOut)) {
                    finalArtifact = polishedOut;
                }
            }

            if (cancelledJobIds.contains(job.getId())) {
                return;
            }

            Path artifactToWrite = finalArtifact;
            HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(
                    src,
                    ctx.policy(),
                    tmp -> Files.copy(artifactToWrite, tmp, StandardCopyOption.REPLACE_EXISTING)
            );

            String afterNow = Instant.now().toString();
            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                    .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, afterNow)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(ctx.mediaFile().getId()))
                    .execute();

            ensureChecksumRecorded(ctx.mediaFile().getId(), ctx.work().getId(), "KOREADER_MD5", KoReaderPartialMd5.computePartialMd5(src), afterNow);
            ensureChecksumRecorded(ctx.mediaFile().getId(), ctx.work().getId(), "SHA256", KoReaderPartialMd5.computeSha256(src), afterNow);

            logs.append("\nADR-03 brokeHardlink=").append(wr.brokeHardlink());
            completeJob(job.getId(), ctx.work().getId(), ctx.mediaFile().getId(), src.toString(), backupPathStr, logs.toString());
        } finally {
            deleteDirQuietly(workTmpDir);
        }
    }

    private void runCbrToCbzJob(ConversionJobsRecord job, Map<String, Object> opts) throws Exception {
        ResolvedFileContext ctx = resolveContext(job.getMediaFileId());
        Path src = ctx.diskPath();
        Path extractDir = Files.createTempDirectory("yolk-cbr-");
        StringBuilder logs = new StringBuilder();
        try {
            List<String> cmd = new ArrayList<>();
            if (isExecutableAvailable("bsdtar")) {
                cmd.addAll(List.of("bsdtar", "-xf", src.toString(), "-C", extractDir.toString()));
            } else if (isExecutableAvailable("7zz")) {
                cmd.addAll(List.of("7zz", "x", "-y", "-o" + extractDir, src.toString()));
            } else if (isExecutableAvailable("7z")) {
                cmd.addAll(List.of("7z", "x", "-y", "-o" + extractDir, src.toString()));
            } else {
                throw new IllegalStateException("Neither bsdtar nor 7zz is installed for CBR/CB7 extraction");
            }

            runExternalProcess(job.getId(), job.getWorkId(), cmd, logs, 300);

            List<Path> extractedFiles;
            try (var walk = Files.walk(extractDir)) {
                extractedFiles = walk.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> extractDir.relativize(p).toString().toLowerCase(Locale.ROOT)))
                        .toList();
            }
            if (extractedFiles.isEmpty()) {
                throw new IOException("No pages extracted from archive");
            }

            String baseName = stripExtension(src.getFileName().toString());
            Path cbzTarget = src.getParent().resolve(baseName + ".cbz").normalize();
            if (!cbzTarget.startsWith(ctx.rootPath())) {
                throw new SecurityException("CBZ target escapes library root");
            }

            HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(cbzTarget, ctx.policy(), tmp -> {
                try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp), StandardCharsets.UTF_8)) {
                    for (Path f : extractedFiles) {
                        String entryName = extractDir.relativize(f).toString().replace('\\', '/');
                        zos.putNextEntry(new ZipEntry(entryName));
                        Files.copy(f, zos);
                        zos.closeEntry();
                    }
                }
            });

            String newRelPath = ctx.rootPath().relativize(cbzTarget).toString().replace('\\', '/');
            String now = Instant.now().toString();
            String cbzFileId = upsertConvertedMediaFile(ctx.work().getId(), "COMIC", "CBZ", ".cbz",
                    newRelPath, cbzTarget.getFileName().toString(), wr, now);
            ensureChecksumRecorded(cbzFileId, ctx.work().getId(), "KOREADER_MD5", KoReaderPartialMd5.computePartialMd5(cbzTarget), now);
            ensureChecksumRecorded(cbzFileId, ctx.work().getId(), "SHA256", KoReaderPartialMd5.computeSha256(cbzTarget), now);

            String backupPath = null;
            if (Boolean.TRUE.equals(opts.get("deleteOriginal"))) {
                if (Boolean.TRUE.equals(opts.get("keepBackup"))) {
                    Path bDir = properties.backupsPath().resolve("pipelines").resolve(ctx.work().getId());
                    Files.createDirectories(bDir);
                    Path bFile = bDir.resolve(src.getFileName() + "." + System.currentTimeMillis() + ".bak");
                    Files.copy(src, bFile, StandardCopyOption.REPLACE_EXISTING);
                    backupPath = bFile.toString();
                }
                Files.deleteIfExists(src);
                writeDsl.deleteFrom(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.ID.eq(ctx.mediaFile().getId()))
                        .execute();
            }

            logs.append("\nRepacked ").append(extractedFiles.size()).append(" entries into ").append(cbzTarget.getFileName());
            completeJob(job.getId(), ctx.work().getId(), cbzFileId, cbzTarget.toString(), backupPath, logs.toString());
        } finally {
            deleteDirQuietly(extractDir);
        }
    }

    private List<String> buildEbookMetaCommand(Path ebookFile, WorksRecord work, boolean embedCover) {
        List<String> cmd = new ArrayList<>();
        cmd.add("ebook-meta");
        cmd.add(ebookFile.toString());
        if (work.getTitle() != null && !work.getTitle().isBlank()) {
            cmd.add("--title");
            cmd.add(work.getTitle());
        }
        List<String> authors = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(work.getId())
                        .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);
        if (!authors.isEmpty()) {
            cmd.add("--authors");
            cmd.add(String.join(" & ", authors));
        }
        if (work.getPublisher() != null && !work.getPublisher().isBlank()) {
            cmd.add("--publisher");
            cmd.add(work.getPublisher());
        }
        if (work.getLanguage() != null && !work.getLanguage().isBlank()) {
            cmd.add("--language");
            cmd.add(work.getLanguage());
        }
        if (work.getDescription() != null && !work.getDescription().isBlank()) {
            cmd.add("--comments");
            cmd.add(work.getDescription());
        }
        var seriesRow = readDsl.select(Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_NUM)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(work.getId()))
                .limit(1)
                .fetchOne();
        if (seriesRow != null) {
            cmd.add("--series");
            cmd.add(seriesRow.value1());
            if (seriesRow.value2() != null) {
                cmd.add("--index");
                cmd.add(String.valueOf(seriesRow.value2()));
            }
        }
        List<String> tags = readDsl.select(Taxonomies.TAXONOMIES.NAME)
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(work.getId()))
                .fetchInto(String.class);
        if (!tags.isEmpty()) {
            cmd.add("--tags");
            cmd.add(String.join(",", tags));
        }
        if (embedCover) {
            coverStorage.resolveCoverVariant(work.getId(), CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.OG)
                    .ifPresent(cover -> {
                        cmd.add("--cover");
                        cmd.add(cover.toString());
                    });
        }
        return cmd;
    }

    private void runExternalProcess(String jobId, String workId, List<String> cmd, StringBuilder logs, int timeoutSeconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        activeProcesses.put(jobId, proc);

        int pct = 15;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (logs.length() < 32_000) {
                    logs.append(line).append('\n');
                }
                if (line.contains("%")) {
                    int parsed = parsePercent(line);
                    if (parsed > pct && parsed < 95) {
                        pct = parsed;
                        updateJobProgress(jobId, workId, pct, line);
                    }
                }
            }
        }
        boolean exited = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!exited) {
            proc.destroyForcibly();
            throw new IOException("External command timed out after " + timeoutSeconds + "s");
        }
        if (cancelledJobIds.contains(jobId)) {
            return;
        }
        if (proc.exitValue() != 0) {
            throw new IOException("Command exited with code " + proc.exitValue() + ": " + tail(logs.toString(), 600));
        }
    }

    private void updateJobProgress(String jobId, String workId, int pct, String message) {
        writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, pct)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, Instant.now().toString())
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .execute();
        broadcastProgress(jobId, workId, "RUNNING", pct, message);
    }

    private void completeJob(String jobId, String workId, String outputMediaFileId, String outputPath, String backupPath, String logs) {
        String now = Instant.now().toString();
        writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.STATUS, "COMPLETED")
                .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, 100)
                .set(ConversionJobs.CONVERSION_JOBS.OUTPUT_MEDIA_FILE_ID, outputMediaFileId)
                .set(ConversionJobs.CONVERSION_JOBS.OUTPUT_PATH, outputPath)
                .set(ConversionJobs.CONVERSION_JOBS.BACKUP_PATH, backupPath)
                .set(ConversionJobs.CONVERSION_JOBS.LOG_OUTPUT, logs)
                .set(ConversionJobs.CONVERSION_JOBS.FINISHED_AT, now)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .execute();
        broadcastProgress(jobId, workId, "COMPLETED", 100, "Completed");
    }

    private void failJob(String jobId, String workId, String error, String logs) {
        String now = Instant.now().toString();
        writeDsl.update(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.STATUS, "FAILED")
                .set(ConversionJobs.CONVERSION_JOBS.ERROR_MESSAGE, error)
                .set(ConversionJobs.CONVERSION_JOBS.LOG_OUTPUT, logs)
                .set(ConversionJobs.CONVERSION_JOBS.FINISHED_AT, now)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .execute();
        broadcastProgress(jobId, workId, "FAILED", 0, error);
    }

    private void broadcastProgress(String jobId, String workId, String status, int progress, String message) {
        eventBus.sendToPermission(Permission.CAN_RUN_TOOLS, "PIPELINE_JOB_PROGRESS", Map.of(
                "jobId", jobId,
                "workId", workId,
                "status", status,
                "progressPercent", progress,
                "message", message == null ? "" : message
        ));
    }

    private String insertJob(String batchId, String jobType, String workId, String mediaFileId,
                             String srcFmt, String targetFmt, Map<String, Object> opts, String userId) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.ID, id)
                .set(ConversionJobs.CONVERSION_JOBS.BATCH_ID, batchId)
                .set(ConversionJobs.CONVERSION_JOBS.JOB_TYPE, jobType)
                .set(ConversionJobs.CONVERSION_JOBS.WORK_ID, workId)
                .set(ConversionJobs.CONVERSION_JOBS.MEDIA_FILE_ID, mediaFileId)
                .set(ConversionJobs.CONVERSION_JOBS.SOURCE_FORMAT, srcFmt)
                .set(ConversionJobs.CONVERSION_JOBS.TARGET_FORMAT, targetFmt)
                .set(ConversionJobs.CONVERSION_JOBS.STATUS, "PENDING")
                .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, 0)
                .set(ConversionJobs.CONVERSION_JOBS.OPTIONS_JSON, writeJson(opts))
                .set(ConversionJobs.CONVERSION_JOBS.TRIGGERED_BY_USER_ID, userId)
                .set(ConversionJobs.CONVERSION_JOBS.RUN_AFTER, now)
                .set(ConversionJobs.CONVERSION_JOBS.CREATED_AT, now)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                .execute();
        return id;
    }

    private String upsertConvertedMediaFile(String workId, String slot, String fileType, String ext,
                                            String relPath, String fileName, HardlinkSafeWriter.WriteResult wr, String now) {
        MediaFilesRecord existing = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.REL_PATH.eq(relPath)))
                .fetchOne();
        if (existing != null) {
            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                    .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                    .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(existing.getId()))
                    .execute();
            return existing.getId();
        }
        String newId = UUID.randomUUID().toString();
        writeDsl.insertInto(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.ID, newId)
                .set(MediaFiles.MEDIA_FILES.WORK_ID, workId)
                .set(MediaFiles.MEDIA_FILES.SLOT, slot == null ? "EBOOK" : slot)
                .set(MediaFiles.MEDIA_FILES.ROLE, "ALTERNATIVE")
                .set(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED, 0)
                .set(MediaFiles.MEDIA_FILES.FILE_TYPE, fileType)
                .set(MediaFiles.MEDIA_FILES.EXTENSION, ext)
                .set(MediaFiles.MEDIA_FILES.IS_FIXED_LAYOUT, 0)
                .set(MediaFiles.MEDIA_FILES.REL_PATH, relPath)
                .set(MediaFiles.MEDIA_FILES.FILE_NAME, fileName)
                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                .set(MediaFiles.MEDIA_FILES.ADDED_AT, now)
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .execute();
        return newId;
    }

    private void ensureChecksumRecorded(String mediaFileId, String workId, String algo, String checksum, String now) {
        if (checksum == null || checksum.isBlank()) return;
        boolean exists = writeDsl.fetchExists(FileChecksums.FILE_CHECKSUMS,
                FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId)
                        .and(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq(algo))
                        .and(FileChecksums.FILE_CHECKSUMS.CHECKSUM.eq(checksum)));
        if (!exists) {
            writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                    .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                    .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, mediaFileId)
                    .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, workId)
                    .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, algo)
                    .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, checksum)
                    .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, now)
                    .execute();
        }
    }

    private record ResolvedFileContext(
            MediaFilesRecord mediaFile,
            WorksRecord work,
            LibrariesRecord library,
            Path rootPath,
            Path diskPath,
            HardlinkSafeWriter.StoragePolicy policy
    ) {}

    private ResolvedFileContext resolveContext(String mediaFileId) {
        MediaFilesRecord mf = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .fetchOne();
        if (mf == null) throw new IllegalStateException("Media file not found: " + mediaFileId);
        WorksRecord work = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(mf.getWorkId())).fetchOne();
        LibrariesRecord lib = writeDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(work.getLibraryId())).fetchOne();
        LibraryRootsRecord root = writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS).where(LibraryRoots.LIBRARY_ROOTS.ID.eq(work.getLibraryRootId())).fetchOne();
        Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
        Path diskPath = rootPath.resolve(mf.getRelPath()).normalize();
        if (!diskPath.startsWith(rootPath) || !Files.exists(diskPath)) {
            throw new IllegalStateException("Media file missing on disk: " + mf.getRelPath());
        }
        return new ResolvedFileContext(mf, work, lib, rootPath, diskPath, fileResolver.storagePolicy(lib));
    }

    private ConversionJobView loadJobOnWrite(String jobId) {
        ConversionJobsRecord rec = writeDsl.selectFrom(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.ID.eq(jobId))
                .fetchOne();
        String title = writeDsl.select(Works.WORKS.TITLE).from(Works.WORKS)
                .where(Works.WORKS.ID.eq(rec.getWorkId()))
                .fetchOneInto(String.class);
        return toView(rec, title);
    }

    private ConversionJobView toView(ConversionJobsRecord r, String workTitle) {
        return new ConversionJobView(
                r.getId(), r.getBatchId(), r.getJobType(), r.getWorkId(), workTitle,
                r.getMediaFileId(), r.getSourceFormat(), r.getTargetFormat(), r.getStatus(),
                r.getProgressPercent() == null ? 0 : r.getProgressPercent(),
                r.getOutputMediaFileId(), r.getOutputPath(), r.getBackupPath(),
                r.getLogOutput(), r.getErrorMessage(), r.getStartedAt(), r.getFinishedAt(), r.getCreatedAt()
        );
    }

    private synchronized void refreshSemaphoreIfNeeded() {
        int desired = Math.max(1, Math.min(8, settings.getInt("convert.max_concurrent")));
        if (desired != configuredConcurrency) {
            concurrencyGuard = new Semaphore(desired);
            configuredConcurrency = desired;
        }
    }

    private boolean isExecutableAvailable(String bin) {
        if (bin == null || bin.isBlank()) return false;
        Path direct = Path.of(bin);
        if (direct.isAbsolute()) {
            return Files.isExecutable(direct);
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return false;
        for (String dir : pathEnv.split(System.getProperty("path.separator"))) {
            Path p = Path.of(dir, bin);
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return true;
            }
        }
        return false;
    }

    private String formatExtension(String fmt) {
        return switch (fmt.toUpperCase(Locale.ROOT)) {
            case "KEPUB" -> ".kepub.epub";
            case "EPUB2", "EPUB3" -> ".epub";
            case "MARKDOWN" -> ".md";
            default -> "." + fmt.toLowerCase(Locale.ROOT);
        };
    }

    private String stripExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".kepub.epub")) {
            return name.substring(0, name.length() - ".kepub.epub".length());
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private int parsePercent(String line) {
        var m = java.util.regex.Pattern.compile("(\\d{1,3})%").matcher(line);
        if (m.find()) {
            return Math.min(99, Math.max(0, Integer.parseInt(m.group(1))));
        }
        return 0;
    }

    private String tail(String s, int max) {
        return s.length() <= max ? s : s.substring(s.length() - max);
    }

    private void deleteDirQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void ensureEnabled() {
        if (!settings.getBoolean("convert.enabled")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Calibre conversion pipelines are disabled in settings");
        }
    }

    private void requireRunPermission(YolkPrincipal principal) {
        if (principal == null || !principal.has(Permission.CAN_RUN_TOOLS)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_RUN_TOOLS permission");
        }
    }

    private void requireViewPermission(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_RUN_TOOLS) && !principal.has(Permission.CAN_ACCESS_TASKS))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_RUN_TOOLS or CAN_ACCESS_TASKS permission");
        }
    }
}
