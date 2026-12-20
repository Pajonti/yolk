package eu.pajonti.yolk.ingestion.drop;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.HybridWatcherService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.ingestion.extractors.MetadataExtractionPipeline;
import eu.pajonti.yolk.jooq.tables.DropFiles;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.Users;
import eu.pajonti.yolk.jooq.tables.records.DropFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.shared.SafeRegexMatcher;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Yolk Drop (/ingest) dual-mode ingestion service (REQ-02-03):
 * - REVIEW mode (BookDrop): stages files in drop_files for interactive diff/regex/bulk review before finalization.
 * - AUTO_INGEST mode (CWA): validates, places directly into target library (respecting duplicate policy & /ingest/<username>/ routing).
 */
@Service
public class YolkDropService {

    private static final Logger log = LoggerFactory.getLogger(YolkDropService.class);

    public record DropFileView(
            String id,
            String fileName,
            String extension,
            String detectedFormat,
            long sizeBytes,
            String status,
            String targetUserId,
            String targetLibraryId,
            Map<String, Object> originalMeta,
            Map<String, Object> fetchedMeta,
            String finalWorkId,
            String errorMessage,
            String createdAt,
            String updatedAt
    ) {}

    public record RegexPreviewItem(
            String dropFileId,
            String fileName,
            boolean matched,
            Map<String, String> extractedGroups,
            String error
    ) {}

    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final LibraryService libraryService;
    private final LibraryScannerService scannerService;
    private final HybridWatcherService watcherService;
    private final MetadataExtractionPipeline extractionPipeline;
    private final WorkUpsertService workUpsertService;
    private final RealtimeEventBus realtimeEventBus;
    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    public YolkDropService(
            YolkProperties properties,
            SettingsRegistry settingsRegistry,
            LibraryService libraryService,
            LibraryScannerService scannerService,
            HybridWatcherService watcherService,
            MetadataExtractionPipeline extractionPipeline,
            WorkUpsertService workUpsertService,
            RealtimeEventBus realtimeEventBus,
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher
    ) {
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.libraryService = libraryService;
        this.scannerService = scannerService;
        this.watcherService = watcherService;
        this.extractionPipeline = extractionPipeline;
        this.workUpsertService = workUpsertService;
        this.realtimeEventBus = realtimeEventBus;
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void catchUpOnStartup() {
        try {
            scanDropFolder();
        } catch (Exception e) {
            log.debug("Yolk Drop startup catch-up skipped: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 10_000)
    public void scheduledSweep() {
        try {
            scanDropFolder();
        } catch (Exception e) {
            log.debug("Yolk Drop scheduled sweep notice: {}", e.getMessage());
        }
    }

    public int scanDropFolder() {
        Path ingestRoot = Path.of(properties.ingestDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(ingestRoot)) {
            return 0;
        }
        List<Path> candidates = scannerService.discoverSupportedFiles(ingestRoot);
        if (candidates.isEmpty()) {
            return 0;
        }

        String mode = settingsRegistry.getString("drop.mode");
        String defaultLibId = resolveDefaultLibraryId();
        int newlyProcessed = 0;

        for (Path file : candidates) {
            String absPath = file.toAbsolutePath().normalize().toString();
            DropFilesRecord existing = readDsl.selectFrom(DropFiles.DROP_FILES)
                    .where(DropFiles.DROP_FILES.FILE_PATH.eq(absPath))
                    .fetchOne();
            if (existing != null && ("PENDING_REVIEW".equals(existing.getStatus()) || "PROCESSING".equals(existing.getStatus()))) {
                continue;
            }
            if (!watcherService.isFileStable(file, 2, 100)) {
                continue;
            }

            FormatSniffer.DetectedFormat fmt;
            try {
                fmt = FormatSniffer.sniff(file);
            } catch (IOException e) {
                continue;
            }
            if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) {
                continue;
            }

            String targetUserId = detectPerUserSubfolder(ingestRoot, file);
            ExtractedMetadata extracted = extractionPipeline.extractForFile(ingestRoot, file, fmt, null);
            String now = Instant.now().toString();
            String id = existing != null ? existing.getId() : UUID.randomUUID().toString();
            long size = 0;
            try {
                size = Files.size(file);
            } catch (IOException ignored) {
                // ignore
            }
            String origJson = writeJson(extracted.toSummaryMap());

            if (existing == null) {
                writeDsl.insertInto(DropFiles.DROP_FILES)
                        .set(DropFiles.DROP_FILES.ID, id)
                        .set(DropFiles.DROP_FILES.FILE_PATH, absPath)
                        .set(DropFiles.DROP_FILES.FILE_NAME, file.getFileName().toString())
                        .set(DropFiles.DROP_FILES.EXTENSION, fmt.canonicalExtension())
                        .set(DropFiles.DROP_FILES.DETECTED_FORMAT, fmt.name())
                        .set(DropFiles.DROP_FILES.SIZE_BYTES, size)
                        .set(DropFiles.DROP_FILES.STATUS, "PENDING_REVIEW")
                        .set(DropFiles.DROP_FILES.TARGET_USER_ID, targetUserId)
                        .set(DropFiles.DROP_FILES.TARGET_LIBRARY_ID, defaultLibId)
                        .set(DropFiles.DROP_FILES.ORIGINAL_META_JSON, origJson)
                        .set(DropFiles.DROP_FILES.CREATED_AT, now)
                        .set(DropFiles.DROP_FILES.UPDATED_AT, now)
                        .execute();
            } else {
                writeDsl.update(DropFiles.DROP_FILES)
                        .set(DropFiles.DROP_FILES.STATUS, "PENDING_REVIEW")
                        .set(DropFiles.DROP_FILES.SIZE_BYTES, size)
                        .set(DropFiles.DROP_FILES.ORIGINAL_META_JSON, origJson)
                        .set(DropFiles.DROP_FILES.ERROR_MESSAGE, (String) null)
                        .set(DropFiles.DROP_FILES.UPDATED_AT, now)
                        .where(DropFiles.DROP_FILES.ID.eq(id))
                        .execute();
            }

            newlyProcessed++;
            if ("AUTO_INGEST".equalsIgnoreCase(mode) && defaultLibId != null) {
                try {
                    finalizeFile(id, defaultLibId, null);
                } catch (Exception e) {
                    log.warn("Auto-ingest failed for drop file {}: {}", file.getFileName(), e.getMessage());
                    markFailed(id, e.getMessage());
                }
            }
        }

        if (newlyProcessed > 0) {
            realtimeEventBus.sendToPermission(Permission.CAN_ACCESS_DROP, "DROP_UPDATED", Map.of(
                    "pendingCount", countPending()
            ));
        }
        return newlyProcessed;
    }

    public List<DropFileView> listDropFiles(String statusFilter) {
        var query = readDsl.selectFrom(DropFiles.DROP_FILES);
        List<DropFilesRecord> rows = (statusFilter != null && !statusFilter.isBlank() && !"ALL".equalsIgnoreCase(statusFilter))
                ? query.where(DropFiles.DROP_FILES.STATUS.eq(statusFilter.toUpperCase()))
                        .orderBy(DropFiles.DROP_FILES.CREATED_AT.desc()).fetch()
                : query.orderBy(DropFiles.DROP_FILES.CREATED_AT.desc()).limit(200).fetch();
        return rows.stream().map(this::toView).toList();
    }

    public long countPending() {
        Long count = readDsl.selectCount().from(DropFiles.DROP_FILES)
                .where(DropFiles.DROP_FILES.STATUS.eq("PENDING_REVIEW"))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    @Transactional
    public DropFileView updatePendingMetadata(String id, String targetLibraryId, Map<String, Object> overrides) {
        DropFilesRecord rec = writeDsl.selectFrom(DropFiles.DROP_FILES)
                .where(DropFiles.DROP_FILES.ID.eq(id))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Drop file not found");
        }
        Map<String, Object> merged = new LinkedHashMap<>(readMap(rec.getFetchedMetaJson() != null ? rec.getFetchedMetaJson() : rec.getOriginalMetaJson()));
        if (overrides != null) {
            merged.putAll(overrides);
        }
        String now = Instant.now().toString();
        var upd = writeDsl.update(DropFiles.DROP_FILES)
                .set(DropFiles.DROP_FILES.FETCHED_META_JSON, writeJson(merged))
                .set(DropFiles.DROP_FILES.UPDATED_AT, now);
        if (targetLibraryId != null && !targetLibraryId.isBlank()) {
            upd = upd.set(DropFiles.DROP_FILES.TARGET_LIBRARY_ID, targetLibraryId);
        }
        upd.where(DropFiles.DROP_FILES.ID.eq(id)).execute();

        DropFilesRecord updated = writeDsl.selectFrom(DropFiles.DROP_FILES).where(DropFiles.DROP_FILES.ID.eq(id)).fetchOne();
        return toView(updated);
    }

    @Transactional
    public List<DropFileView> bulkUpdatePending(List<String> ids, String targetLibraryId, Map<String, Object> overrides) {
        List<DropFileView> out = new ArrayList<>();
        for (String id : ids) {
            out.add(updatePendingMetadata(id, targetLibraryId, overrides));
        }
        return out;
    }

    public List<RegexPreviewItem> previewRegexPattern(String regex, List<String> dropFileIds) {
        List<DropFilesRecord> sample;
        if (dropFileIds != null && !dropFileIds.isEmpty()) {
            sample = readDsl.selectFrom(DropFiles.DROP_FILES)
                    .where(DropFiles.DROP_FILES.ID.in(dropFileIds))
                    .limit(5)
                    .fetch();
        } else {
            sample = readDsl.selectFrom(DropFiles.DROP_FILES)
                    .where(DropFiles.DROP_FILES.STATUS.eq("PENDING_REVIEW"))
                    .orderBy(DropFiles.DROP_FILES.CREATED_AT.desc())
                    .limit(5)
                    .fetch();
        }
        List<RegexPreviewItem> previews = new ArrayList<>();
        for (DropFilesRecord rec : sample) {
            String stem = stripExtension(rec.getFileName());
            try {
                Map<String, String> groups = SafeRegexMatcher.matchNamedGroups(regex, stem, Duration.ofSeconds(5));
                previews.add(new RegexPreviewItem(rec.getId(), rec.getFileName(), !groups.isEmpty(), groups, null));
            } catch (SafeRegexMatcher.RegexTimeoutException e) {
                previews.add(new RegexPreviewItem(rec.getId(), rec.getFileName(), false, Map.of(), "Regex timed out (anti-ReDoS 5s limit)"));
            } catch (Exception e) {
                previews.add(new RegexPreviewItem(rec.getId(), rec.getFileName(), false, Map.of(), e.getMessage()));
            }
        }
        return previews;
    }

    @Transactional
    public int applyRegexPattern(String regex, List<String> dropFileIds) {
        List<DropFilesRecord> targets = (dropFileIds != null && !dropFileIds.isEmpty())
                ? writeDsl.selectFrom(DropFiles.DROP_FILES).where(DropFiles.DROP_FILES.ID.in(dropFileIds)).fetch()
                : writeDsl.selectFrom(DropFiles.DROP_FILES).where(DropFiles.DROP_FILES.STATUS.eq("PENDING_REVIEW")).fetch();

        int matchedCount = 0;
        for (DropFilesRecord rec : targets) {
            String stem = stripExtension(rec.getFileName());
            Map<String, String> groups = SafeRegexMatcher.matchNamedGroups(regex, stem, Duration.ofSeconds(5));
            if (groups.isEmpty()) continue;

            Map<String, Object> overrides = new LinkedHashMap<>();
            if (groups.containsKey("title")) overrides.put("title", groups.get("title"));
            if (groups.containsKey("subtitle")) overrides.put("subtitle", groups.get("subtitle"));
            if (groups.containsKey("author")) overrides.put("authors", List.of(groups.get("author")));
            if (groups.containsKey("series")) overrides.put("seriesName", groups.get("series"));
            if (groups.containsKey("seriesPosition")) overrides.put("seriesPosition", groups.get("seriesPosition"));
            if (groups.containsKey("year") && groups.get("year").matches("\\d{4}")) {
                overrides.put("publishedYear", Integer.parseInt(groups.get("year")));
            }
            if (!overrides.isEmpty()) {
                updatePendingMetadata(rec.getId(), null, overrides);
                matchedCount++;
            }
        }
        return matchedCount;
    }

    public DropFileView finalizeFile(String id, String explicitLibraryId, Map<String, Object> finalOverrides) {
        DropFilesRecord rec = readDsl.selectFrom(DropFiles.DROP_FILES)
                .where(DropFiles.DROP_FILES.ID.eq(id))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Drop file not found");
        }
        String libId = firstNonBlank(explicitLibraryId, rec.getTargetLibraryId(), resolveDefaultLibraryId());
        if (libId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target library is required to finalize drop file");
        }
        LibrariesRecord lib = libraryService.findRecord(libId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Target library not found"));
        List<LibraryRootsRecord> roots = libraryService.listRoots(libId);
        if (roots.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target library has no root folder");
        }

        Path sourcePath = Path.of(rec.getFilePath()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(sourcePath)) {
            markFailed(id, "Source file no longer exists in /ingest");
            throw new ResponseStatusException(HttpStatus.GONE, "Source file no longer exists in /ingest");
        }

        // Merge original + fetched + finalOverrides
        Map<String, Object> mergedMap = new LinkedHashMap<>(readMap(rec.getOriginalMetaJson()));
        mergedMap.putAll(readMap(rec.getFetchedMetaJson()));
        if (finalOverrides != null) {
            mergedMap.putAll(finalOverrides);
        }

        FormatSniffer.DetectedFormat fmt = FormatSniffer.DetectedFormat.valueOf(rec.getDetectedFormat());
        Path ingestRoot = Path.of(properties.ingestDir()).toAbsolutePath().normalize();
        ExtractedMetadata meta = extractionPipeline.extractForFile(ingestRoot, sourcePath, fmt, null);
        applyMapOverrides(meta, mergedMap);

        Path rootPath = Path.of(roots.getFirst().getPath()).toAbsolutePath().normalize();
        String authorDir = sanitizeSegment(meta.getAuthors().isEmpty() ? "Unknown Author" : meta.getAuthors().iterator().next());
        Path targetDir = rootPath.resolve(authorDir).normalize();
        Path targetFile = targetDir.resolve(sourcePath.getFileName().toString()).normalize();
        if (!targetFile.startsWith(rootPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Computed destination outside library root");
        }

        String dupPolicy = settingsRegistry.getString("drop.duplicate_policy");
        if (Files.exists(targetFile)) {
            if ("IGNORE".equalsIgnoreCase(dupPolicy)) {
                markFailed(id, "Duplicate file already exists in library: " + targetFile.getFileName());
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate file already exists in target library");
            } else if ("NEW_RECORD".equalsIgnoreCase(dupPolicy)) {
                String stem = stripExtension(targetFile.getFileName().toString());
                String ext = fmt.canonicalExtension();
                targetFile = targetDir.resolve(stem + "_" + UUID.randomUUID().toString().substring(0, 6) + "." + ext);
            }
        }

        try {
            Files.createDirectories(targetDir);
            byte[] fileBytes = Files.readAllBytes(sourcePath);
            HardlinkSafeWriter.StoragePolicy policy = HardlinkSafeWriter.StoragePolicy.valueOf(lib.getStoragePolicy());
            HardlinkSafeWriter.writeSafely(targetFile, policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY
                    ? HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE : policy, tmp -> Files.write(tmp, fileBytes));

            String rel = rootPath.relativize(targetFile).toString().replace('\\', '/');
            String slot = switch (fmt.slot()) {
                case COMIC -> "COMIC";
                case AUDIOBOOK -> "AUDIOBOOK";
                default -> "EBOOK";
            };
            String workId = workUpsertService.upsertFileWork(
                    libId, roots.getFirst().getId(), null, targetFile, rel, fmt, slot, "PRIMARY", false, meta
            );

            if (settingsRegistry.getBoolean("drop.delete_source_after_ingest")) {
                Files.deleteIfExists(sourcePath);
            }

            String now = Instant.now().toString();
            writeDsl.update(DropFiles.DROP_FILES)
                    .set(DropFiles.DROP_FILES.STATUS, "FINALIZED")
                    .set(DropFiles.DROP_FILES.TARGET_LIBRARY_ID, libId)
                    .set(DropFiles.DROP_FILES.FINAL_WORK_ID, workId)
                    .set(DropFiles.DROP_FILES.ERROR_MESSAGE, (String) null)
                    .set(DropFiles.DROP_FILES.UPDATED_AT, now)
                    .where(DropFiles.DROP_FILES.ID.eq(id))
                    .execute();

            realtimeEventBus.sendToPermission(Permission.CAN_ACCESS_DROP, "DROP_UPDATED", Map.of(
                    "pendingCount", countPending(),
                    "finalizedWorkId", workId
            ));
            if (rec.getTargetUserId() != null && !rec.getTargetUserId().isBlank()) {
                eventPublisher.publishEvent(new DropFinalizedEvent(id, workId, rec.getTargetUserId()));
            }
            return toView(readDsl.selectFrom(DropFiles.DROP_FILES).where(DropFiles.DROP_FILES.ID.eq(id)).fetchOne());
        } catch (IOException e) {
            markFailed(id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to finalize drop file: " + e.getMessage());
        }
    }

    public List<DropFileView> finalizeBulk(List<String> ids, String libraryId) {
        List<DropFileView> done = new ArrayList<>();
        for (String id : ids) {
            done.add(finalizeFile(id, libraryId, null));
        }
        return done;
    }

    @Transactional
    public void rejectFile(String id, boolean deleteFromDisk) {
        DropFilesRecord rec = writeDsl.selectFrom(DropFiles.DROP_FILES)
                .where(DropFiles.DROP_FILES.ID.eq(id))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Drop file not found");
        }
        if (deleteFromDisk) {
            try {
                Path p = Path.of(rec.getFilePath()).toAbsolutePath().normalize();
                Path ingestRoot = Path.of(properties.ingestDir()).toAbsolutePath().normalize();
                if (p.startsWith(ingestRoot)) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException ignored) {
                // ignore
            }
        }
        writeDsl.update(DropFiles.DROP_FILES)
                .set(DropFiles.DROP_FILES.STATUS, "REJECTED")
                .set(DropFiles.DROP_FILES.UPDATED_AT, Instant.now().toString())
                .where(DropFiles.DROP_FILES.ID.eq(id))
                .execute();
    }

    private void markFailed(String id, String err) {
        writeDsl.update(DropFiles.DROP_FILES)
                .set(DropFiles.DROP_FILES.STATUS, "FAILED")
                .set(DropFiles.DROP_FILES.ERROR_MESSAGE, err)
                .set(DropFiles.DROP_FILES.UPDATED_AT, Instant.now().toString())
                .where(DropFiles.DROP_FILES.ID.eq(id))
                .execute();
    }

    private String detectPerUserSubfolder(Path ingestRoot, Path file) {
        Path rel = ingestRoot.relativize(file);
        if (rel.getNameCount() < 2) return null;
        String firstDir = rel.getName(0).toString();
        return readDsl.select(Users.USERS.ID)
                .from(Users.USERS)
                .where(Users.USERS.USERNAME.eq(firstDir))
                .fetchOne(0, String.class);
    }

    private String resolveDefaultLibraryId() {
        String configured = settingsRegistry.getString("drop.default_library_id");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return readDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .orderBy(Libraries.LIBRARIES.DISPLAY_ORDER.asc())
                .limit(1)
                .fetchOne(0, String.class);
    }

    private void applyMapOverrides(ExtractedMetadata meta, Map<String, Object> map) {
        if (map.get("title") instanceof String s && !s.isBlank()) meta.setTitle(s);
        if (map.get("subtitle") instanceof String s) meta.setSubtitle(s);
        if (map.get("description") instanceof String s) meta.setDescription(s);
        if (map.get("publisher") instanceof String s) meta.setPublisher(s);
        if (map.get("language") instanceof String s) meta.setLanguage(s);
        if (map.get("isbn13") instanceof String s) meta.setIsbn13(s);
        if (map.get("isbn10") instanceof String s) meta.setIsbn10(s);
        if (map.get("asin") instanceof String s) meta.setAsin(s);
        if (map.get("seriesName") instanceof String s) meta.setSeriesName(s);
        if (map.get("seriesPosition") instanceof String s) meta.setSeriesPositionStr(s);
        if (map.get("publishedYear") instanceof Number n) meta.setPublishedYear(n.intValue());
        if (map.get("authors") instanceof List<?> list && !list.isEmpty()) {
            meta.getAuthors().clear();
            for (Object item : list) {
                if (item != null) meta.addAuthor(String.valueOf(item));
            }
        }
    }

    private DropFileView toView(DropFilesRecord r) {
        return new DropFileView(
                r.getId(),
                r.getFileName(),
                r.getExtension(),
                r.getDetectedFormat(),
                r.getSizeBytes(),
                r.getStatus(),
                r.getTargetUserId(),
                r.getTargetLibraryId(),
                readMap(r.getOriginalMetaJson()),
                r.getFetchedMetaJson() == null ? null : readMap(r.getFetchedMetaJson()),
                r.getFinalWorkId(),
                r.getErrorMessage(),
                r.getCreatedAt(),
                r.getUpdatedAt()
        );
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String stripExtension(String fileName) {
        if (fileName.toLowerCase().endsWith(".kepub.epub")) {
            return fileName.substring(0, fileName.length() - 11);
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private String sanitizeSegment(String raw) {
        String s = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "Unknown" : s.substring(0, Math.min(s.length(), 100));
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
