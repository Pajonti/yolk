package eu.pajonti.yolk.duplicates;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.jooq.tables.DuplicateBookKeys;
import eu.pajonti.yolk.jooq.tables.DuplicateResolutions;
import eu.pajonti.yolk.jooq.tables.Editions;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.UserFileProgress;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.DuplicateResolutionsRecord;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.pipelines.CalibrePipelineService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Duplicate Resolution Engine (6 strategies, dry-run preview, automatic backups, free disk check,
 * active pipeline cancellation) + Attach File / Detach File work management (REQ-03-07).
 */
@Service
public class DuplicateResolutionService {

    public static final Set<String> STRATEGIES = Set.of(
            "newest", "oldest", "merge", "highest_quality_format", "most_metadata", "largest_file_size"
    );

    public record ResolveRequest(
            List<String> workIds,
            String strategy,
            String survivorWorkId,
            Boolean deleteDiskFiles,
            Boolean createBackup
    ) {}

    public record ResolutionPreview(
            String strategy,
            String survivorWorkId,
            String survivorTitle,
            List<String> removedWorkIds,
            int filesReparented,
            int filesDeleted,
            long bytesToFree,
            long freeDiskBytes,
            boolean diskSpaceSufficient,
            boolean backupEnabled,
            List<String> warnings
    ) {}

    public record ResolutionResult(
            String resolutionId,
            String strategy,
            String survivorWorkId,
            List<String> removedWorkIds,
            int filesReparented,
            int filesDeleted,
            int jobsCancelled,
            long bytesFreed,
            String backupDir
    ) {}

    public record ResolutionHistoryView(
            String id,
            String strategy,
            String survivorWorkId,
            String removedWorkIdsJson,
            String backupDir,
            long bytesFreed,
            String summaryJson,
            String createdAt
    ) {}

    public record AttachFileRequest(String targetWorkId, Boolean deleteEmptySourceWork) {}
    public record DetachFileRequest(String newWorkTitle) {}
    public record FileReparentResult(String mediaFileId, String sourceWorkId, String targetWorkId, boolean sourceWorkDeleted) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final DuplicateDetectionService detectionService;
    private final CalibrePipelineService pipelineService;
    private final WorkUpsertService workUpsertService;
    private final CatalogService catalogService;
    private final CoverStorageService coverStorage;
    private final SettingsRegistry settings;
    private final YolkProperties properties;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    public DuplicateResolutionService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            DuplicateDetectionService detectionService,
            CalibrePipelineService pipelineService,
            WorkUpsertService workUpsertService,
            CatalogService catalogService,
            CoverStorageService coverStorage,
            SettingsRegistry settings,
            YolkProperties properties,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.detectionService = detectionService;
        this.pipelineService = pipelineService;
        this.workUpsertService = workUpsertService;
        this.catalogService = catalogService;
        this.coverStorage = coverStorage;
        this.settings = settings;
        this.properties = properties;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public ResolutionPreview preview(YolkPrincipal principal, ResolveRequest req) {
        requireResolvePermission(principal);
        PlanContext ctx = buildPlan(readDsl, req);
        return ctx.preview();
    }

    @Transactional
    public ResolutionResult execute(YolkPrincipal principal, ResolveRequest req, String ip, String ua) {
        requireResolvePermission(principal);
        PlanContext ctx = buildPlan(writeDsl, req);
        ResolutionPreview preview = ctx.preview();

        if (!preview.diskSpaceSufficient()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Insufficient free disk space for duplicate backup/resolution (available=" + preview.freeDiskBytes() + " bytes)");
        }

        String resolutionId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        boolean isMerge = "merge".equals(ctx.strategy());
        boolean deleteDisk = req.deleteDiskFiles() == null || req.deleteDiskFiles();
        boolean createBackup = preview.backupEnabled();

        Path backupDir = null;
        if (createBackup) {
            try {
                backupDir = properties.backupsPath().resolve("duplicates").resolve(resolutionId);
                Files.createDirectories(backupDir);
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to create duplicate backup dir: " + e.getMessage());
            }
        }

        int filesReparented = 0;
        int filesDeleted = 0;
        int jobsCancelled = 0;
        long bytesFreed = 0L;

        String survivorId = ctx.survivor().getId();
        Map<String, LibrariesRecord> libs = new HashMap<>();
        Map<String, LibraryRootsRecord> roots = new HashMap<>();

        for (WorksRecord victim : ctx.victims()) {
            jobsCancelled += pipelineService.cancelJobsForWork(victim.getId());

            List<MediaFilesRecord> victimFiles = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(victim.getId()))
                    .fetch();

            LibrariesRecord vLib = libs.computeIfAbsent(victim.getLibraryId(), id ->
                    writeDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(id)).fetchOne());
            LibraryRootsRecord vRoot = victim.getLibraryRootId() == null ? null : roots.computeIfAbsent(victim.getLibraryRootId(), id ->
                    writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS).where(LibraryRoots.LIBRARY_ROOTS.ID.eq(id)).fetchOne());
            boolean readOnlyLib = vLib != null && "READ_ONLY".equalsIgnoreCase(vLib.getStoragePolicy());

            if (isMerge) {
                // Re-parent metadata, identifiers, shelves, notebook, progress, custom fields & unique media files
                mergeWorkMetadataIntoSurvivor(victim, ctx.survivor(), now);
                for (MediaFilesRecord mf : victimFiles) {
                    boolean dupRel = writeDsl.fetchExists(MediaFiles.MEDIA_FILES,
                            MediaFiles.MEDIA_FILES.WORK_ID.eq(survivorId)
                                    .and(MediaFiles.MEDIA_FILES.REL_PATH.eq(mf.getRelPath())));
                    if (!dupRel) {
                        writeDsl.update(MediaFiles.MEDIA_FILES)
                                .set(MediaFiles.MEDIA_FILES.WORK_ID, survivorId)
                                .set(MediaFiles.MEDIA_FILES.ROLE, "ALTERNATIVE")
                                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                                .where(MediaFiles.MEDIA_FILES.ID.eq(mf.getId()))
                                .execute();
                        writeDsl.update(FileChecksums.FILE_CHECKSUMS)
                                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, survivorId)
                                .where(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mf.getId()))
                                .execute();
                        writeDsl.update(UserFileProgress.USER_FILE_PROGRESS)
                                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, survivorId)
                                .where(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                                .execute();
                        filesReparented++;
                    } else {
                        long freed = backupAndOptionallyDeleteFile(mf, vRoot, backupDir, deleteDisk && !readOnlyLib);
                        bytesFreed += freed;
                        filesDeleted++;
                    }
                }
                // Back up victim metadata manifest JSON even in merge mode so the backup folder always exists cleanly
                if (backupDir != null) {
                    writeBackupManifest(backupDir, victim, victimFiles);
                }
            } else {
                // Non-merge: backup files and delete victim files on disk (unless READ_ONLY or deleteDisk=false)
                for (MediaFilesRecord mf : victimFiles) {
                    long freed = backupAndOptionallyDeleteFile(mf, vRoot, backupDir, deleteDisk && !readOnlyLib);
                    bytesFreed += freed;
                    filesDeleted++;
                }
            }

            // Hard delete victim work from DB (cascades remaining child rows)
            coverStorage.deleteWorkCovers(victim.getId());
            writeDsl.deleteFrom(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                    .where(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID.eq(victim.getId()))
                    .execute();
            writeDsl.deleteFrom(Works.WORKS)
                    .where(Works.WORKS.ID.eq(victim.getId()))
                    .execute();
        }

        // Recompute survivor media_mode, FTS5 summary & duplicate keys
        recomputeWorkMediaModeOn(writeDsl, survivorId, now);
        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, survivorId);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        WorksRecord updatedSurvivor = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(survivorId)).fetchOne();
        if (updatedSurvivor != null) {
            detectionService.reindexWorkOn(writeDsl, updatedSurvivor, now);
        }

        List<String> removedIds = ctx.victims().stream().map(WorksRecord::getId).toList();
        Map<String, Object> summary = Map.of(
                "filesReparented", filesReparented,
                "filesDeleted", filesDeleted,
                "jobsCancelled", jobsCancelled,
                "bytesFreed", bytesFreed
        );

        writeDsl.insertInto(DuplicateResolutions.DUPLICATE_RESOLUTIONS)
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.ID, resolutionId)
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.STRATEGY, ctx.strategy())
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.SURVIVOR_WORK_ID, survivorId)
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.REMOVED_WORK_IDS_JSON, writeJson(removedIds))
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.BACKUP_DIR, backupDir != null ? backupDir.toString() : null)
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.BYTES_FREED, (int) Math.min(Integer.MAX_VALUE, bytesFreed))
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.SUMMARY_JSON, writeJson(summary))
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.RESOLVED_BY_USER_ID, principal.userId())
                .set(DuplicateResolutions.DUPLICATE_RESOLUTIONS.CREATED_AT, now)
                .execute();

        audit.record(AuditAction.DUPLICATES_RESOLVED, "WARN", principal, "WORK", survivorId, ip, ua, Map.of(
                "resolutionId", resolutionId,
                "strategy", ctx.strategy(),
                "removedWorkIds", removedIds,
                "filesReparented", filesReparented,
                "filesDeleted", filesDeleted,
                "bytesFreed", bytesFreed
        ));

        return new ResolutionResult(
                resolutionId, ctx.strategy(), survivorId, removedIds,
                filesReparented, filesDeleted, jobsCancelled, bytesFreed,
                backupDir != null ? backupDir.toString() : null
        );
    }

    public List<ResolutionHistoryView> listHistory(YolkPrincipal principal, int limit) {
        requireResolvePermission(principal);
        int safe = Math.max(1, Math.min(100, limit));
        return readDsl.selectFrom(DuplicateResolutions.DUPLICATE_RESOLUTIONS)
                .orderBy(DuplicateResolutions.DUPLICATE_RESOLUTIONS.CREATED_AT.desc())
                .limit(safe)
                .fetch(r -> new ResolutionHistoryView(
                        r.getId(), r.getStrategy(), r.getSurvivorWorkId(),
                        r.getRemovedWorkIdsJson(), r.getBackupDir(),
                        r.getBytesFreed() == null ? 0L : r.getBytesFreed().longValue(),
                        r.getSummaryJson(), r.getCreatedAt()
                ));
    }

    /**
     * Attach an existing MediaFile onto another target Work (dual-slot / alternative format).
     */
    @Transactional
    public FileReparentResult attachFile(YolkPrincipal principal, String mediaFileId, AttachFileRequest req, String ip, String ua) {
        if (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.has(Permission.CAN_MANAGE_LIBRARY)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA permission");
        }
        if (req == null || req.targetWorkId() == null || req.targetWorkId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "targetWorkId is required");
        }
        MediaFilesRecord mf = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .fetchOne();
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Media file not found");
        }
        WorksRecord target = writeDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(req.targetWorkId()).and(Works.WORKS.DELETED_AT.isNull()))
                .fetchOne();
        if (target == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target work not found");
        }
        String sourceWorkId = mf.getWorkId();
        if (sourceWorkId.equals(target.getId())) {
            return new FileReparentResult(mediaFileId, sourceWorkId, target.getId(), false);
        }

        String now = Instant.now().toString();
        writeDsl.update(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.WORK_ID, target.getId())
                .set(MediaFiles.MEDIA_FILES.ROLE, "ALTERNATIVE")
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .execute();
        writeDsl.update(FileChecksums.FILE_CHECKSUMS)
                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, target.getId())
                .where(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId))
                .execute();
        writeDsl.update(UserFileProgress.USER_FILE_PROGRESS)
                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, target.getId())
                .where(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mediaFileId))
                .execute();

        recomputeWorkMediaModeOn(writeDsl, target.getId(), now);
        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, target.getId());

        boolean sourceDeleted = false;
        long remainingInSource = writeDsl.selectCount().from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(sourceWorkId))
                .fetchOne(0, Long.class);
        if (remainingInSource == 0 && Boolean.TRUE.equals(req.deleteEmptySourceWork())) {
            writeDsl.deleteFrom(Works.WORKS).where(Works.WORKS.ID.eq(sourceWorkId)).execute();
            sourceDeleted = true;
        } else {
            recomputeWorkMediaModeOn(writeDsl, sourceWorkId, now);
        }

        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.WORK_UPDATED, "INFO", principal, "MEDIA_FILE", mediaFileId, ip, ua, Map.of(
                "action", "ATTACH_FILE",
                "sourceWorkId", sourceWorkId,
                "targetWorkId", target.getId(),
                "sourceDeleted", sourceDeleted
        ));
        return new FileReparentResult(mediaFileId, sourceWorkId, target.getId(), sourceDeleted);
    }

    /**
     * Detach a MediaFile from a multi-file Work into a brand-new independent Work.
     */
    @Transactional
    public FileReparentResult detachFile(YolkPrincipal principal, String mediaFileId, DetachFileRequest req, String ip, String ua) {
        if (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.has(Permission.CAN_MANAGE_LIBRARY)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA permission");
        }
        MediaFilesRecord mf = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .fetchOne();
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Media file not found");
        }
        String sourceWorkId = mf.getWorkId();
        long siblingCount = writeDsl.selectCount().from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(sourceWorkId))
                .fetchOne(0, Long.class);
        if (siblingCount <= 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Cannot detach the only file of a work");
        }

        WorksRecord source = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(sourceWorkId)).fetchOne();
        String newWorkId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String title = (req != null && req.newWorkTitle() != null && !req.newWorkTitle().isBlank())
                ? TextNormalizer.toCanonicalNfc(req.newWorkTitle())
                : source.getTitle() + " (" + mf.getFileType() + ")";
        String mediaMode = "AUDIOBOOK".equals(mf.getSlot()) ? "AUDIOBOOK"
                : ("COMIC".equals(mf.getSlot()) ? "COMIC" : "EBOOK");

        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, newWorkId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, source.getLibraryId())
                .set(Works.WORKS.LIBRARY_ROOT_ID, source.getLibraryRootId())
                .set(Works.WORKS.MEDIA_MODE, mediaMode)
                .set(Works.WORKS.IS_PHYSICAL, 0)
                .set(Works.WORKS.TITLE, title)
                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                .set(Works.WORKS.LANGUAGE, source.getLanguage())
                .set(Works.WORKS.PUBLISHER, source.getPublisher())
                .set(Works.WORKS.PUBLISHED_YEAR, source.getPublishedYear())
                .set(Works.WORKS.IS_MISSING, 0)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();

        // Copy contributor links from source work
        var contribs = writeDsl.selectFrom(WorkContributors.WORK_CONTRIBUTORS)
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(sourceWorkId))
                .fetch();
        for (var c : contribs) {
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, newWorkId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, c.getContributorId())
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, c.getRole())
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, c.getSortOrder())
                    .onConflictDoNothing()
                    .execute();
        }

        writeDsl.update(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.WORK_ID, newWorkId)
                .set(MediaFiles.MEDIA_FILES.ROLE, "PRIMARY")
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .execute();
        writeDsl.update(FileChecksums.FILE_CHECKSUMS)
                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, newWorkId)
                .where(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId))
                .execute();
        writeDsl.update(UserFileProgress.USER_FILE_PROGRESS)
                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, newWorkId)
                .where(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mediaFileId))
                .execute();

        recomputeWorkMediaModeOn(writeDsl, sourceWorkId, now);
        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, newWorkId);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);

        audit.record(AuditAction.WORK_CREATED, "INFO", principal, "MEDIA_FILE", mediaFileId, ip, ua, Map.of(
                "action", "DETACH_FILE",
                "sourceWorkId", sourceWorkId,
                "newWorkId", newWorkId
        ));
        return new FileReparentResult(mediaFileId, sourceWorkId, newWorkId, false);
    }

    private record PlanContext(
            String strategy,
            WorksRecord survivor,
            List<WorksRecord> victims,
            ResolutionPreview preview
    ) {}

    private PlanContext buildPlan(DSLContext dsl, ResolveRequest req) {
        if (req == null || req.workIds() == null || req.workIds().size() < 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least 2 workIds are required");
        }
        String strategy = req.strategy() == null || req.strategy().isBlank()
                ? "merge"
                : req.strategy().trim().toLowerCase(Locale.ROOT);
        if (!STRATEGIES.contains(strategy)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported resolution strategy: " + strategy);
        }

        List<String> distinctIds = req.workIds().stream().distinct().toList();
        List<WorksRecord> works = dsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.in(distinctIds).and(Works.WORKS.DELETED_AT.isNull()))
                .fetch();
        if (works.size() < 2) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "At least 2 active works must exist for duplicate resolution");
        }

        WorksRecord survivor = selectSurvivor(dsl, works, strategy, req.survivorWorkId());
        List<WorksRecord> victims = works.stream().filter(w -> !w.getId().equals(survivor.getId())).toList();

        boolean isMerge = "merge".equals(strategy);
        boolean backupEnabled = req.createBackup() != null ? req.createBackup() : settings.getBoolean("duplicates.auto_backup");
        int filesReparented = 0;
        int filesDeleted = 0;
        long bytesToFree = 0L;
        long backupNeededBytes = 0L;
        List<String> warnings = new ArrayList<>();

        for (WorksRecord v : victims) {
            List<MediaFilesRecord> vFiles = dsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(v.getId()))
                    .fetch();
            LibrariesRecord vLib = dsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(v.getLibraryId())).fetchOne();
            if (vLib != null && "READ_ONLY".equalsIgnoreCase(vLib.getStoragePolicy())) {
                warnings.add("Library '" + vLib.getName() + "' is READ_ONLY — disk files will not be deleted");
            }
            for (MediaFilesRecord mf : vFiles) {
                long sz = mf.getSizeBytes() == null ? 0L : mf.getSizeBytes();
                if (isMerge) {
                    boolean dupRel = dsl.fetchExists(MediaFiles.MEDIA_FILES,
                            MediaFiles.MEDIA_FILES.WORK_ID.eq(survivor.getId())
                                    .and(MediaFiles.MEDIA_FILES.REL_PATH.eq(mf.getRelPath())));
                    if (!dupRel) {
                        filesReparented++;
                    } else {
                        filesDeleted++;
                        bytesToFree += sz;
                        if (backupEnabled) backupNeededBytes += sz;
                    }
                } else {
                    filesDeleted++;
                    bytesToFree += sz;
                    if (backupEnabled) backupNeededBytes += sz;
                }
            }
        }

        long freeDiskBytes = resolveUsableDiskSpace();
        long minRequiredBytes = ((long) settings.getInt("duplicates.min_free_disk_mb")) * 1024L * 1024L;
        boolean diskSufficient = !backupEnabled || (freeDiskBytes >= (minRequiredBytes + backupNeededBytes));
        if (!diskSufficient) {
            warnings.add("Free disk space below configured duplicates.min_free_disk_mb threshold");
        }

        ResolutionPreview preview = new ResolutionPreview(
                strategy, survivor.getId(), survivor.getTitle(),
                victims.stream().map(WorksRecord::getId).toList(),
                filesReparented, filesDeleted, bytesToFree,
                freeDiskBytes, diskSufficient, backupEnabled, warnings
        );
        return new PlanContext(strategy, survivor, victims, preview);
    }

    private WorksRecord selectSurvivor(DSLContext dsl, List<WorksRecord> works, String strategy, String explicitSurvivorId) {
        if (explicitSurvivorId != null && !explicitSurvivorId.isBlank()) {
            return works.stream()
                    .filter(w -> w.getId().equals(explicitSurvivorId))
                    .findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "survivorWorkId is not in workIds"));
        }

        List<String> formatOrder = Arrays.stream(settings.getString("duplicates.format_priority").split(","))
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .toList();

        return switch (strategy) {
            case "newest" -> works.stream()
                    .max(Comparator.comparing(WorksRecord::getAddedAt).thenComparing(WorksRecord::getId))
                    .orElseThrow();
            case "oldest" -> works.stream()
                    .min(Comparator.comparing(WorksRecord::getAddedAt).thenComparing(WorksRecord::getId))
                    .orElseThrow();
            case "largest_file_size" -> works.stream()
                    .max(Comparator.comparingLong((WorksRecord w) -> totalSizeForWork(dsl, w.getId()))
                            .thenComparing(WorksRecord::getId))
                    .orElseThrow();
            case "highest_quality_format" -> works.stream()
                    .min(Comparator.comparingInt((WorksRecord w) -> bestFormatRank(dsl, w.getId(), formatOrder))
                            .thenComparingInt(w -> -detectionService.computeMetadataScore(dsl, w)))
                    .orElseThrow();
            default -> // "most_metadata" or "merge"
                    works.stream()
                            .max(Comparator.comparingInt((WorksRecord w) -> detectionService.computeMetadataScore(dsl, w))
                                    .thenComparingLong(w -> totalSizeForWork(dsl, w.getId())))
                            .orElseThrow();
        };
    }

    private void mergeWorkMetadataIntoSurvivor(WorksRecord victim, WorksRecord survivor, String now) {
        String sId = survivor.getId();
        String vId = victim.getId();

        // Fill missing scalar fields on survivor
        var upd = writeDsl.update(Works.WORKS).set(Works.WORKS.UPDATED_AT, now);
        boolean changed = false;
        if ((survivor.getDescription() == null || survivor.getDescription().isBlank()) && victim.getDescription() != null) {
            upd = upd.set(Works.WORKS.DESCRIPTION, victim.getDescription());
            changed = true;
        }
        if ((survivor.getPublisher() == null || survivor.getPublisher().isBlank()) && victim.getPublisher() != null) {
            upd = upd.set(Works.WORKS.PUBLISHER, victim.getPublisher());
            changed = true;
        }
        if (survivor.getPublishedYear() == null && victim.getPublishedYear() != null) {
            upd = upd.set(Works.WORKS.PUBLISHED_YEAR, victim.getPublishedYear());
            changed = true;
        }
        if (survivor.getPageCount() == null && victim.getPageCount() != null) {
            upd = upd.set(Works.WORKS.PAGE_COUNT, victim.getPageCount());
            changed = true;
        }
        if ((survivor.getLanguage() == null || survivor.getLanguage().isBlank()) && victim.getLanguage() != null) {
            upd = upd.set(Works.WORKS.LANGUAGE, victim.getLanguage());
            changed = true;
        }
        if (changed) {
            upd.where(Works.WORKS.ID.eq(sId)).execute();
        }

        // Re-parent editions
        writeDsl.update(Editions.EDITIONS)
                .set(Editions.EDITIONS.WORK_ID, sId)
                .set(Editions.EDITIONS.IS_PRIMARY, 0)
                .where(Editions.EDITIONS.WORK_ID.eq(vId))
                .execute();

        // Merge identifiers, contributors, series, taxonomies, shelves, custom values, notebook, progress
        for (var idr : writeDsl.selectFrom(WorkIdentifiers.WORK_IDENTIFIERS).where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(WorkIdentifiers.WORK_IDENTIFIERS)
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.ID, UUID.randomUUID().toString())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID, sId)
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE, idr.getProviderType())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID, idr.getExternalId())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.RATING, idr.getRating())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.REVIEW_COUNT, idr.getReviewCount())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.CREATED_AT, now)
                    .onConflictDoNothing()
                    .execute();
        }
        for (var cr : writeDsl.selectFrom(WorkContributors.WORK_CONTRIBUTORS).where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, sId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, cr.getContributorId())
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, cr.getRole())
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, cr.getSortOrder())
                    .onConflictDoNothing()
                    .execute();
        }
        for (var sr : writeDsl.selectFrom(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(WorkSeries.WORK_SERIES)
                    .set(WorkSeries.WORK_SERIES.WORK_ID, sId)
                    .set(WorkSeries.WORK_SERIES.SERIES_ID, sr.getSeriesId())
                    .set(WorkSeries.WORK_SERIES.POSITION_STR, sr.getPositionStr())
                    .set(WorkSeries.WORK_SERIES.POSITION_NUM, sr.getPositionNum())
                    .set(WorkSeries.WORK_SERIES.SOURCE, sr.getSource())
                    .onConflictDoNothing()
                    .execute();
        }
        for (var tr : writeDsl.selectFrom(WorkTaxonomies.WORK_TAXONOMIES).where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(WorkTaxonomies.WORK_TAXONOMIES)
                    .set(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID, sId)
                    .set(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID, tr.getTaxonomyId())
                    .onConflictDoNothing()
                    .execute();
        }
        for (var si : writeDsl.selectFrom(ShelfItems.SHELF_ITEMS).where(ShelfItems.SHELF_ITEMS.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(ShelfItems.SHELF_ITEMS)
                    .set(ShelfItems.SHELF_ITEMS.SHELF_ID, si.getShelfId())
                    .set(ShelfItems.SHELF_ITEMS.WORK_ID, sId)
                    .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, si.getSortOrder())
                    .set(ShelfItems.SHELF_ITEMS.ADDED_AT, si.getAddedAt())
                    .onConflictDoNothing()
                    .execute();
        }
        for (var cv : writeDsl.selectFrom(WorkCustomValues.WORK_CUSTOM_VALUES).where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(vId)).fetch()) {
            writeDsl.insertInto(WorkCustomValues.WORK_CUSTOM_VALUES)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID, sId)
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID, cv.getFieldId())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT, cv.getValueText())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM, cv.getValueNum())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL, cv.getValueBool())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_JSON, cv.getValueJson())
                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.UPDATED_AT, now)
                    .onConflictDoNothing()
                    .execute();
        }
        writeDsl.update(NotebookEntries.NOTEBOOK_ENTRIES)
                .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, sId)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(vId))
                .execute();

        // Merge user progress keeping the higher progress percent / non-null personal rating
        for (var vp : writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS).where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(vId)).fetch()) {
            var sp = writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                    .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(vp.getUserId())
                            .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(sId)))
                    .fetchOne();
            if (sp == null) {
                writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                        .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, vp.getUserId())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, sId)
                        .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, vp.getReadStatus())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, vp.getPersonalRating())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, vp.getProgressPercent())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_STARTED, vp.getDateStarted())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, vp.getDateFinished())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, vp.getLastReadAt())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                        .execute();
            } else if ((vp.getProgressPercent() != null && (sp.getProgressPercent() == null || vp.getProgressPercent() > sp.getProgressPercent()))
                    || (sp.getPersonalRating() == null && vp.getPersonalRating() != null)) {
                writeDsl.update(UserWorkProgress.USER_WORK_PROGRESS)
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT,
                                Math.max(sp.getProgressPercent() == null ? 0.0 : sp.getProgressPercent(),
                                        vp.getProgressPercent() == null ? 0.0 : vp.getProgressPercent()))
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING,
                                sp.getPersonalRating() != null ? sp.getPersonalRating() : vp.getPersonalRating())
                        .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                        .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(vp.getUserId())
                                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(sId)))
                        .execute();
            }
        }
    }

    private long backupAndOptionallyDeleteFile(MediaFilesRecord mf, LibraryRootsRecord root, Path backupDir, boolean deleteDisk) {
        if (root == null || mf.getRelPath() == null) return 0L;
        Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
        Path filePath = rootPath.resolve(mf.getRelPath()).normalize();
        if (!filePath.startsWith(rootPath) || !Files.exists(filePath)) return 0L;

        long size = 0L;
        try {
            if (Files.isRegularFile(filePath)) {
                size = Files.size(filePath);
                if (backupDir != null) {
                    Path bFile = backupDir.resolve(mf.getId() + "_" + filePath.getFileName());
                    Files.copy(filePath, bFile, StandardCopyOption.REPLACE_EXISTING);
                }
                if (deleteDisk) {
                    Files.deleteIfExists(filePath);
                    return size;
                }
            }
        } catch (IOException ignored) {
        }
        return 0L;
    }

    private void writeBackupManifest(Path backupDir, WorksRecord victim, List<MediaFilesRecord> files) {
        try {
            Map<String, Object> manifest = Map.of(
                    "workId", victim.getId(),
                    "title", victim.getTitle(),
                    "files", files.stream().map(MediaFilesRecord::getRelPath).toList(),
                    "backedUpAt", Instant.now().toString()
            );
            Files.writeString(backupDir.resolve("manifest_" + victim.getId() + ".json"), writeJson(manifest));
        } catch (IOException ignored) {
        }
    }

    private void recomputeWorkMediaModeOn(DSLContext dsl, String workId, String now) {
        List<String> slots = dsl.selectDistinct(MediaFiles.MEDIA_FILES.SLOT)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .fetchInto(String.class);
        if (slots.isEmpty()) return;
        boolean hasAudio = slots.contains("AUDIOBOOK");
        boolean hasText = slots.contains("EBOOK") || slots.contains("COMIC");
        String mode = (hasAudio && hasText) ? "BOTH" : (hasAudio ? "AUDIOBOOK" : (slots.contains("COMIC") ? "COMIC" : "EBOOK"));
        dsl.update(Works.WORKS)
                .set(Works.WORKS.MEDIA_MODE, mode)
                .set(Works.WORKS.UPDATED_AT, now)
                .where(Works.WORKS.ID.eq(workId))
                .execute();
    }

    private long totalSizeForWork(DSLContext dsl, String workId) {
        Long sum = dsl.select(org.jooq.impl.DSL.coalesce(org.jooq.impl.DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES), 0L))
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .fetchOne(0, Long.class);
        return sum == null ? 0L : sum;
    }

    private int bestFormatRank(DSLContext dsl, String workId, List<String> priority) {
        List<String> fmts = dsl.select(MediaFiles.MEDIA_FILES.FILE_TYPE)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .fetchInto(String.class);
        int best = Integer.MAX_VALUE;
        for (String f : fmts) {
            int idx = priority.indexOf(f.toUpperCase(Locale.ROOT));
            best = Math.min(best, idx >= 0 ? idx : 999);
        }
        return best;
    }

    private long resolveUsableDiskSpace() {
        try {
            Path p = properties.backupsPath();
            Files.createDirectories(p);
            FileStore store = Files.getFileStore(p);
            return store.getUsableSpace();
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private void requireResolvePermission(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_DELETE_BOOK) && !principal.has(Permission.CAN_MANAGE_LIBRARY))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_DELETE_BOOK or CAN_MANAGE_LIBRARY permission");
        }
    }
}
