package eu.pajonti.yolk.ingestion;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.ingestion.extractors.MetadataExtractionPipeline;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.shared.TaskExecutionTracker;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Incremental & force-rescan library scanner (REQ-01-01, REQ-02-02):
 * - Supports BOOK_PER_FILE and BOOK_PER_FOLDER (with audiobook/ Audio Absorption into dual-slot BOTH).
 * - Reconciles out-of-band file moves/renames via Inode AND PendingDeletionPool + KOReader partialMD5.
 * - Marks vanished files is_missing=1 without destroying user progress, shelves or notebook entries.
 * - Serialized single-worker scan executor avoiding SQLite & disk contention.
 */
@Service
public class LibraryScannerService {

    private static final Logger log = LoggerFactory.getLogger(LibraryScannerService.class);

    public static final Set<String> IGNORED_DIR_NAMES = Set.of(
            "@eadir", ".stversions", ".zfs", "#recycle", ".trash", ".trash-1000", "__macosx", ".git", ".caltrash"
    );
    public static final Set<String> TEMP_EXTENSIONS = Set.of(
            "part", "crdownload", "download", "uploading", "temp", "tmp", "bak"
    );

    public record ScanSummary(
            String libraryId,
            int scannedFiles,
            int addedOrUpdated,
            int movedReconciled,
            int skippedUnchanged,
            int markedMissing,
            boolean cancelled
    ) {}

    private final LibraryService libraryService;
    private final MetadataExtractionPipeline extractionPipeline;
    private final WorkUpsertService workUpsertService;
    private final TaskExecutionTracker taskTracker;
    private final RealtimeEventBus realtimeEventBus;
    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ObjectMapper objectMapper;
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("yolk-scanner").factory()
    );

    public LibraryScannerService(
            LibraryService libraryService,
            MetadataExtractionPipeline extractionPipeline,
            WorkUpsertService workUpsertService,
            TaskExecutionTracker taskTracker,
            RealtimeEventBus realtimeEventBus,
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ObjectMapper objectMapper
    ) {
        this.libraryService = libraryService;
        this.extractionPipeline = extractionPipeline;
        this.workUpsertService = workUpsertService;
        this.taskTracker = taskTracker;
        this.realtimeEventBus = realtimeEventBus;
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.objectMapper = objectMapper;
    }

    public String triggerAsyncScan(String libraryId, boolean forceRescan, String triggeredBy) {
        LibrariesRecord lib = libraryService.findRecord(libraryId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found"));
        Optional<TaskExecutionTracker.RunningTaskHandle> handleOpt = taskTracker.tryStart(
                "LIBRARY_SCAN", "scan:" + libraryId, triggeredBy, "Scanning library " + lib.getName()
        );
        if (handleOpt.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Scan already running for this library");
        }
        TaskExecutionTracker.RunningTaskHandle handle = handleOpt.get();
        scanExecutor.submit(() -> {
            try {
                ScanSummary summary = scanLibrarySync(libraryId, forceRescan, handle);
                handle.complete(String.format("Scanned %d files (%d added/updated, %d moved, %d missing)",
                        summary.scannedFiles(), summary.addedOrUpdated(), summary.movedReconciled(), summary.markedMissing()));
            } catch (Exception e) {
                log.error("Library scan failed for {}: {}", libraryId, e.getMessage(), e);
                handle.fail(e);
            }
        });
        return handle.id();
    }

    public ScanSummary scanLibrarySync(String libraryId, boolean forceRescan, TaskExecutionTracker.RunningTaskHandle handle) {
        LibrariesRecord lib = libraryService.findRecord(libraryId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found"));
        List<LibraryRootsRecord> roots = libraryService.listRoots(libraryId);
        List<String> precedence = parseStringList(lib.getMetadataPrecedenceJson());
        List<String> allowedFormats = parseStringList(lib.getAllowedFormatsJson()).stream()
                .map(s -> s.toUpperCase(Locale.ROOT)).toList();

        // Snapshot existing media files for this library
        List<MediaFilesRecord> existingFiles = readDsl.select(MediaFiles.MEDIA_FILES.fields())
                .from(MediaFiles.MEDIA_FILES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(MediaFiles.MEDIA_FILES.WORK_ID))
                .where(Works.WORKS.LIBRARY_ID.eq(libraryId).and(Works.WORKS.DELETED_AT.isNull()))
                .fetchInto(MediaFilesRecord.class);

        Map<String, MediaFilesRecord> byRelPath = new HashMap<>();
        Map<Long, MediaFilesRecord> byInode = new HashMap<>();
        for (MediaFilesRecord mf : existingFiles) {
            byRelPath.put(mf.getRelPath(), mf);
            if (mf.getInode() != null) {
                byInode.putIfAbsent(mf.getInode(), mf);
            }
        }

        // Map checksums -> MediaFilesRecord for pending-deletion move reconciliation
        Map<String, MediaFilesRecord> byPartialMd5 = loadChecksumsForFiles(existingFiles);

        Set<String> seenFileIds = new HashSet<>();
        int scanned = 0;
        int addedOrUpdated = 0;
        int movedReconciled = 0;
        int skipped = 0;
        boolean cancelled = false;

        boolean bookPerFolder = "BOOK_PER_FOLDER".equalsIgnoreCase(lib.getOrganizationMode());

        for (LibraryRootsRecord rootRec : roots) {
            Path rootPath = Path.of(rootRec.getPath()).toAbsolutePath().normalize();
            if (!Files.isDirectory(rootPath)) {
                log.warn("Library root missing: {}", rootPath);
                continue;
            }

            List<Path> discoveredFiles = discoverSupportedFiles(rootPath);
            int total = Math.max(1, discoveredFiles.size());

            if (bookPerFolder) {
                // Group files by work directory (absorbing /audiobook subfolder into parent work dir!)
                Map<Path, List<Path>> groupedByWorkDir = new LinkedHashMap<>();
                for (Path f : discoveredFiles) {
                    Path parent = f.getParent();
                    if (parent == null) continue;
                    Path workDir = parent;
                    if (parent.getFileName() != null
                            && parent.getFileName().toString().equalsIgnoreCase("audiobook")
                            && parent.getParent() != null
                            && !parent.getParent().equals(rootPath)) {
                        workDir = parent.getParent();
                    }
                    groupedByWorkDir.computeIfAbsent(workDir, k -> new ArrayList<>()).add(f);
                }

                int dirIdx = 0;
                int totalDirs = Math.max(1, groupedByWorkDir.size());
                for (Map.Entry<Path, List<Path>> entry : groupedByWorkDir.entrySet()) {
                    if (handle != null && handle.isCancelled()) {
                        cancelled = true;
                        break;
                    }
                    dirIdx++;
                    if (handle != null) {
                        handle.progress((dirIdx * 90) / totalDirs, "Scanning " + entry.getKey().getFileName());
                    }

                    List<Path> dirFiles = entry.getValue();
                    List<Path> audioTracks = new ArrayList<>();
                    List<Path> docFiles = new ArrayList<>();
                    for (Path f : dirFiles) {
                        FormatSniffer.DetectedFormat fmt = safeSniff(f);
                        if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) continue;
                        if (!allowedFormats.isEmpty() && !allowedFormats.contains(fmt.name())) continue;
                        if (fmt.slot() == FormatSniffer.MediaSlot.AUDIOBOOK) {
                            audioTracks.add(f);
                        } else {
                            docFiles.add(f);
                        }
                    }

                    String folderWorkId = findExistingWorkIdForFiles(rootPath, dirFiles, byRelPath);
                    for (int i = 0; i < docFiles.size(); i++) {
                        Path f = docFiles.get(i);
                        scanned++;
                        String rel = toRelPath(rootPath, f);
                        MediaFilesRecord existing = byRelPath.get(rel);
                        if (!forceRescan && isUnchanged(existing, f)) {
                            seenFileIds.add(existing.getId());
                            skipped++;
                            if (folderWorkId == null) folderWorkId = existing.getWorkId();
                            continue;
                        }
                        FormatSniffer.DetectedFormat fmt = safeSniff(f);
                        String slot = fmt.slot() == FormatSniffer.MediaSlot.COMIC ? "COMIC" : "EBOOK";
                        String role = i == 0 ? "PRIMARY" : "ALTERNATIVE";
                        ExtractedMetadata meta = extractionPipeline.extractForFile(rootPath, f, fmt, precedence);
                        folderWorkId = workUpsertService.upsertFileWork(
                                libraryId, rootRec.getId(), folderWorkId, f, rel, fmt, slot, role, false, meta
                        );
                        markFileSeen(folderWorkId, rel, seenFileIds);
                        addedOrUpdated++;
                    }

                    if (!audioTracks.isEmpty()) {
                        scanned += audioTracks.size();
                        Path audioTarget = audioTracks.size() == 1 ? audioTracks.getFirst() : entry.getKey();
                        String rel = toRelPath(rootPath, audioTarget);
                        FormatSniffer.DetectedFormat fmt = safeSniff(audioTracks.getFirst());
                        ExtractedMetadata meta = audioTracks.size() == 1
                                ? extractionPipeline.extractForFile(rootPath, audioTracks.getFirst(), fmt, precedence)
                                : extractionPipeline.extractForAudioFolder(rootPath, entry.getKey(), audioTracks, precedence);
                        folderWorkId = workUpsertService.upsertFileWork(
                                libraryId, rootRec.getId(), folderWorkId, audioTarget, rel, fmt, "AUDIOBOOK", "PRIMARY",
                                audioTracks.size() > 1, meta
                        );
                        markFileSeen(folderWorkId, rel, seenFileIds);
                        addedOrUpdated++;
                    }
                }
            } else {
                // BOOK_PER_FILE mode (groups multi-track audio folders automatically, 1 file = 1 work for ebooks/comics)
                Map<Path, List<Path>> multiAudioFolders = new LinkedHashMap<>();
                List<Path> singleFiles = new ArrayList<>();
                Map<Path, List<Path>> audioByDir = new LinkedHashMap<>();

                for (Path f : discoveredFiles) {
                    FormatSniffer.DetectedFormat fmt = safeSniff(f);
                    if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) continue;
                    if (!allowedFormats.isEmpty() && !allowedFormats.contains(fmt.name())) continue;
                    if (fmt.slot() == FormatSniffer.MediaSlot.AUDIOBOOK && f.getParent() != null && !f.getParent().equals(rootPath)) {
                        audioByDir.computeIfAbsent(f.getParent(), k -> new ArrayList<>()).add(f);
                    } else {
                        singleFiles.add(f);
                    }
                }
                for (Map.Entry<Path, List<Path>> ae : audioByDir.entrySet()) {
                    if (ae.getValue().size() > 1) {
                        multiAudioFolders.put(ae.getKey(), ae.getValue());
                    } else {
                        singleFiles.add(ae.getValue().getFirst());
                    }
                }

                for (Path f : singleFiles) {
                    if (handle != null && handle.isCancelled()) {
                        cancelled = true;
                        break;
                    }
                    scanned++;
                    if (handle != null && scanned % 5 == 0) {
                        handle.progress((scanned * 90) / total, "Scanning " + f.getFileName());
                    }

                    String rel = toRelPath(rootPath, f);
                    MediaFilesRecord existing = byRelPath.get(rel);
                    if (!forceRescan && isUnchanged(existing, f)) {
                        seenFileIds.add(existing.getId());
                        skipped++;
                        continue;
                    }

                    // Reconcile out-of-band move/rename via Inode first, then partialMD5
                    MediaFilesRecord movedFrom = null;
                    if (existing == null) {
                        movedFrom = findMovedSource(f, rootPath, byInode, byPartialMd5, seenFileIds);
                    }
                    if (movedFrom != null) {
                        reconcileMove(movedFrom, f, rel);
                        seenFileIds.add(movedFrom.getId());
                        movedReconciled++;
                        continue;
                    }

                    FormatSniffer.DetectedFormat fmt = safeSniff(f);
                    if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) continue;
                    String slot = switch (fmt.slot()) {
                        case COMIC -> "COMIC";
                        case AUDIOBOOK -> "AUDIOBOOK";
                        default -> "EBOOK";
                    };
                    ExtractedMetadata meta = extractionPipeline.extractForFile(rootPath, f, fmt, precedence);
                    String workId = existing != null ? existing.getWorkId() : null;
                    String savedWorkId = workUpsertService.upsertFileWork(
                            libraryId, rootRec.getId(), workId, f, rel, fmt, slot, "PRIMARY", false, meta
                    );
                    markFileSeen(savedWorkId, rel, seenFileIds);
                    addedOrUpdated++;
                }

                for (Map.Entry<Path, List<Path>> af : multiAudioFolders.entrySet()) {
                    if (handle != null && handle.isCancelled()) {
                        cancelled = true;
                        break;
                    }
                    scanned += af.getValue().size();
                    String rel = toRelPath(rootPath, af.getKey());
                    MediaFilesRecord existing = byRelPath.get(rel);
                    FormatSniffer.DetectedFormat fmt = safeSniff(af.getValue().getFirst());
                    ExtractedMetadata meta = extractionPipeline.extractForAudioFolder(rootPath, af.getKey(), af.getValue(), precedence);
                    String savedWorkId = workUpsertService.upsertFileWork(
                            libraryId, rootRec.getId(), existing != null ? existing.getWorkId() : null,
                            af.getKey(), rel, fmt, "AUDIOBOOK", "PRIMARY", true, meta
                    );
                    markFileSeen(savedWorkId, rel, seenFileIds);
                    addedOrUpdated++;
                }
            }
        }

        int markedMissing = 0;
        if (!cancelled) {
            String now = Instant.now().toString();
            for (MediaFilesRecord mf : existingFiles) {
                if (!seenFileIds.contains(mf.getId()) && mf.getIsMissing() == 0) {
                    writeDsl.update(MediaFiles.MEDIA_FILES)
                            .set(MediaFiles.MEDIA_FILES.IS_MISSING, 1)
                            .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                            .where(MediaFiles.MEDIA_FILES.ID.eq(mf.getId()))
                            .execute();
                    // If all media files of this work are missing, mark work missing (never delete!)
                    Integer aliveFiles = writeDsl.selectCount().from(MediaFiles.MEDIA_FILES)
                            .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(mf.getWorkId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                            .fetchOne(0, Integer.class);
                    if (aliveFiles == null || aliveFiles == 0) {
                        writeDsl.update(Works.WORKS)
                                .set(Works.WORKS.IS_MISSING, 1)
                                .set(Works.WORKS.UPDATED_AT, now)
                                .where(Works.WORKS.ID.eq(mf.getWorkId()).and(Works.WORKS.IS_PHYSICAL.eq(0)))
                                .execute();
                    }
                    markedMissing++;
                }
            }
            libraryService.touchLastScan(libraryId);
            realtimeEventBus.sendToAdmins("CATALOG_UPDATED", Map.of(
                    "libraryId", libraryId,
                    "addedOrUpdated", addedOrUpdated,
                    "movedReconciled", movedReconciled,
                    "markedMissing", markedMissing
            ));
        }

        return new ScanSummary(libraryId, scanned, addedOrUpdated, movedReconciled, skipped, markedMissing, cancelled);
    }

    public boolean scanSingleFile(String libraryId, Path file) {
        LibrariesRecord lib = libraryService.findRecord(libraryId).orElse(null);
        if (lib == null || !Files.isRegularFile(file)) return false;
        Path abs = file.toAbsolutePath().normalize();
        LibraryRootsRecord matchedRoot = null;
        for (LibraryRootsRecord r : libraryService.listRoots(libraryId)) {
            Path rp = Path.of(r.getPath()).toAbsolutePath().normalize();
            if (abs.startsWith(rp)) {
                matchedRoot = r;
                break;
            }
        }
        if (matchedRoot == null) return false;
        FormatSniffer.DetectedFormat fmt = safeSniff(abs);
        if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) return false;

        Path rootPath = Path.of(matchedRoot.getPath()).toAbsolutePath().normalize();
        String rel = toRelPath(rootPath, abs);
        MediaFilesRecord existing = readDsl.select(MediaFiles.MEDIA_FILES.fields())
                .from(MediaFiles.MEDIA_FILES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(MediaFiles.MEDIA_FILES.WORK_ID))
                .where(Works.WORKS.LIBRARY_ID.eq(libraryId).and(MediaFiles.MEDIA_FILES.REL_PATH.eq(rel)))
                .fetchOneInto(MediaFilesRecord.class);

        String slot = switch (fmt.slot()) {
            case COMIC -> "COMIC";
            case AUDIOBOOK -> "AUDIOBOOK";
            default -> "EBOOK";
        };
        List<String> precedence = parseStringList(lib.getMetadataPrecedenceJson());
        ExtractedMetadata meta = extractionPipeline.extractForFile(rootPath, abs, fmt, precedence);
        workUpsertService.upsertFileWork(
                libraryId, matchedRoot.getId(), existing != null ? existing.getWorkId() : null,
                abs, rel, fmt, slot, "PRIMARY", false, meta
        );
        return true;
    }

    public List<Path> discoverSupportedFiles(Path rootPath) {
        List<Path> files = new ArrayList<>();
        Set<String> ignoreGlobs = loadIgnorePatterns(rootPath);
        try {
            Files.walkFileTree(rootPath, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(rootPath)) {
                        String name = dir.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (IGNORED_DIR_NAMES.contains(name) || name.startsWith(".trash") || ignoreGlobs.contains(name)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    String name = file.getFileName().toString();
                    if (name.startsWith(".") || name.equalsIgnoreCase("thumbs.db")) {
                        return FileVisitResult.CONTINUE;
                    }
                    String ext = FormatSniffer.extractExtension(name);
                    if (TEMP_EXTENSIONS.contains(ext) || !FormatSniffer.isSupportedExtension(name)) {
                        return FileVisitResult.CONTINUE;
                    }
                    files.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("Error walking library root {}: {}", rootPath, e.getMessage());
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private MediaFilesRecord findMovedSource(
            Path newFile,
            Path rootPath,
            Map<Long, MediaFilesRecord> byInode,
            Map<String, MediaFilesRecord> byPartialMd5,
            Set<String> alreadySeen
    ) {
        // 1. Inode match (instantaneous rename/move on same FS)
        Long ino = HardlinkSafeWriter.readInode(newFile);
        if (ino != null) {
            MediaFilesRecord candidate = byInode.get(ino);
            if (candidate != null && !alreadySeen.contains(candidate.getId())) {
                Path oldPath = rootPath.resolve(candidate.getRelPath()).normalize();
                if (!Files.exists(oldPath)) {
                    return candidate;
                }
            }
        }
        // 2. PendingDeletionPool + KOReader partialMD5 match (cross-FS move or copy+delete)
        try {
            String md5 = KoReaderPartialMd5.computePartialMd5(newFile);
            MediaFilesRecord candidate = byPartialMd5.get(md5);
            if (candidate != null && !alreadySeen.contains(candidate.getId())) {
                Path oldPath = rootPath.resolve(candidate.getRelPath()).normalize();
                if (!Files.exists(oldPath)) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {
            // Best effort
        }
        return null;
    }

    private void reconcileMove(MediaFilesRecord mf, Path newFile, String newRelPath) {
        String now = Instant.now().toString();
        Long ino = HardlinkSafeWriter.readInode(newFile);
        long size = 0;
        long mtime = 0;
        try {
            size = Files.size(newFile);
            mtime = Files.getLastModifiedTime(newFile).toMillis();
        } catch (IOException ignored) {
            // ignore
        }
        writeDsl.update(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.REL_PATH, newRelPath)
                .set(MediaFiles.MEDIA_FILES.FILE_NAME, newFile.getFileName().toString())
                .set(MediaFiles.MEDIA_FILES.INODE, ino)
                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, size)
                .set(MediaFiles.MEDIA_FILES.MTIME_MS, mtime)
                .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mf.getId()))
                .execute();
        writeDsl.update(Works.WORKS)
                .set(Works.WORKS.IS_MISSING, 0)
                .set(Works.WORKS.UPDATED_AT, now)
                .where(Works.WORKS.ID.eq(mf.getWorkId()))
                .execute();
        log.info("Reconciled moved file {} -> {} (preserved workId={})", mf.getRelPath(), newRelPath, mf.getWorkId());
    }

    private Map<String, MediaFilesRecord> loadChecksumsForFiles(List<MediaFilesRecord> files) {
        if (files.isEmpty()) return Map.of();
        Map<String, MediaFilesRecord> byId = new HashMap<>();
        for (MediaFilesRecord mf : files) byId.put(mf.getId(), mf);

        Map<String, MediaFilesRecord> map = new HashMap<>();
        var rows = readDsl.select(FileChecksums.FILE_CHECKSUMS.CHECKSUM, FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID)
                .from(FileChecksums.FILE_CHECKSUMS)
                .where(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq("KOREADER_MD5")
                        .and(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.in(byId.keySet())))
                .fetch();
        for (var r : rows) {
            MediaFilesRecord mf = byId.get(r.value2());
            if (mf != null) {
                map.putIfAbsent(r.value1(), mf);
            }
        }
        return map;
    }

    private boolean isUnchanged(MediaFilesRecord existing, Path file) {
        if (existing == null || existing.getIsMissing() == 1) return false;
        try {
            long size = Files.size(file);
            long mtime = Files.getLastModifiedTime(file).toMillis();
            Long ino = HardlinkSafeWriter.readInode(file);
            return existing.getSizeBytes() == size
                    && existing.getMtimeMs() == mtime
                    && (ino == null || ino.equals(existing.getInode()));
        } catch (IOException e) {
            return false;
        }
    }

    private String findExistingWorkIdForFiles(Path rootPath, List<Path> files, Map<String, MediaFilesRecord> byRelPath) {
        for (Path f : files) {
            MediaFilesRecord mf = byRelPath.get(toRelPath(rootPath, f));
            if (mf != null) return mf.getWorkId();
        }
        return null;
    }

    private void markFileSeen(String workId, String relPath, Set<String> seenFileIds) {
        String id = writeDsl.select(MediaFiles.MEDIA_FILES.ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.REL_PATH.eq(relPath)))
                .fetchOne(0, String.class);
        if (id != null) {
            seenFileIds.add(id);
        }
    }

    private Set<String> loadIgnorePatterns(Path rootPath) {
        Set<String> out = new HashSet<>();
        for (String fname : List.of(".yolkignore", ".binderyignore")) {
            Path p = rootPath.resolve(fname);
            if (Files.isRegularFile(p)) {
                try {
                    for (String line : Files.readAllLines(p)) {
                        String t = line.trim().toLowerCase(Locale.ROOT);
                        if (!t.isEmpty() && !t.startsWith("#")) {
                            out.add(t);
                        }
                    }
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
        return out;
    }

    private FormatSniffer.DetectedFormat safeSniff(Path file) {
        try {
            return FormatSniffer.sniff(file);
        } catch (IOException e) {
            return FormatSniffer.DetectedFormat.UNKNOWN;
        }
    }

    private String toRelPath(Path root, Path target) {
        return root.relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}
