package eu.pajonti.yolk.ingestion;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Web upload controller supporting multi-file & webkitdirectory folder uploads (REQ-02-04):
 * - Atomic `.uploading` -> rename placement
 * - 409 Conflict anti-collision with explicit `overwrite=true`
 * - Routing directly to a library OR into Yolk Drop (/ingest)
 * - Attaching alternative/supplementary formats and replacing binaries safely via HardlinkSafeWriter
 */
@RestController
@RequestMapping("/api/v1")
public class UploadController {

    public record UploadedItemResult(String fileName, String relativePath, String destination, String format) {}

    private final YolkProperties properties;
    private final LibraryService libraryService;
    private final LibraryScannerService scannerService;
    private final WorkUpsertService workUpsertService;
    private final AuditService auditService;
    private final DSLContext readDsl;
    private final DSLContext writeDsl;

    public UploadController(
            YolkProperties properties,
            LibraryService libraryService,
            LibraryScannerService scannerService,
            WorkUpsertService workUpsertService,
            AuditService auditService,
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl
    ) {
        this.properties = properties;
        this.libraryService = libraryService;
        this.scannerService = scannerService;
        this.workUpsertService = workUpsertService;
        this.auditService = auditService;
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> uploadFiles(
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "relativePaths", required = false) List<String> relativePaths,
            @RequestParam(value = "target", defaultValue = "drop") String target,
            @RequestParam(value = "libraryId", required = false) String libraryId,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
            HttpServletRequest req
    ) throws IOException {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_UPLOAD);
        if (files == null || files.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one file is required");
        }

        Path destBase;
        boolean routeDirect = "library".equalsIgnoreCase(target);
        if (routeDirect) {
            if (libraryId == null || libraryId.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "libraryId is required when target=library");
            }
            List<LibraryRootsRecord> roots = libraryService.listRoots(libraryId);
            if (roots.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Target library has no root folder configured");
            }
            destBase = Path.of(roots.getFirst().getPath()).toAbsolutePath().normalize();
        } else {
            destBase = Path.of(properties.ingestDir()).toAbsolutePath().normalize();
        }
        Files.createDirectories(destBase);

        List<UploadedItemResult> results = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            MultipartFile mf = files.get(i);
            String rawRel = (relativePaths != null && i < relativePaths.size() && relativePaths.get(i) != null && !relativePaths.get(i).isBlank())
                    ? relativePaths.get(i)
                    : mf.getOriginalFilename();
            String safeRel = sanitizeRelativePath(rawRel);
            if (safeRel.isEmpty()) {
                continue;
            }

            Path finalPath = destBase.resolve(safeRel).normalize();
            if (!finalPath.startsWith(destBase)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid upload path");
            }
            if (Files.exists(finalPath) && !overwrite) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "File already exists: " + safeRel);
            }

            Files.createDirectories(finalPath.getParent());
            Path uploading = finalPath.resolveSibling("." + finalPath.getFileName() + "." + UUID.randomUUID() + ".uploading");
            try (InputStream in = mf.getInputStream()) {
                Files.copy(in, uploading, StandardCopyOption.REPLACE_EXISTING);
                FormatSniffer.DetectedFormat fmt = FormatSniffer.sniff(uploading);
                if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) {
                    Files.deleteIfExists(uploading);
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported or invalid file format: " + safeRel);
                }
                Files.move(uploading, finalPath, StandardCopyOption.REPLACE_EXISTING);
                if (routeDirect) {
                    scannerService.scanSingleFile(libraryId, finalPath);
                }
                results.add(new UploadedItemResult(finalPath.getFileName().toString(), safeRel, target, fmt.name()));
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(uploading);
                throw e;
            }
        }

        auditService.record(AuditAction.FILE_UPLOADED, "INFO", actor, routeDirect ? "LIBRARY" : "DROP",
                routeDirect ? libraryId : "ingest", req.getRemoteAddr(), req.getHeader("User-Agent"),
                Map.of("count", results.size()));
        return Map.of("uploaded", results.size(), "items", results);
    }

    @PostMapping(value = "/works/{workId}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> uploadWorkFile(
            @PathVariable String workId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "role", defaultValue = "ALTERNATIVE") String role,
            @RequestParam(value = "replaceFileId", required = false) String replaceFileId,
            HttpServletRequest req
    ) throws IOException {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_UPLOAD);
        WorksRecord work = readDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (work == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        LibrariesRecord lib = readDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(work.getLibraryId())).fetchOne();
        List<LibraryRootsRecord> roots = libraryService.listRoots(work.getLibraryId());
        if (lib == null || roots.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Library root unavailable");
        }
        Path rootPath = Path.of(roots.getFirst().getPath()).toAbsolutePath().normalize();
        HardlinkSafeWriter.StoragePolicy policy = HardlinkSafeWriter.StoragePolicy.valueOf(lib.getStoragePolicy());

        if (replaceFileId != null && !replaceFileId.isBlank()) {
            MediaFilesRecord existing = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(replaceFileId).and(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId)))
                    .fetchOne();
            if (existing == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Media file not found");
            }
            Path existingPath = rootPath.resolve(existing.getRelPath()).normalize();
            byte[] incomingBytes = file.getBytes();
            HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(existingPath, policy, tmp -> Files.write(tmp, incomingBytes));
            String now = Instant.now().toString();
            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                    .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(replaceFileId))
                    .execute();
            workUpsertService.recordPartialMd5(replaceFileId, workId, existingPath, now);
            return Map.of("replaced", true, "fileId", replaceFileId, "brokeHardlink", wr.brokeHardlink());
        }

        String safeName = sanitizeRelativePath(file.getOriginalFilename());
        Path targetDir = rootPath;
        MediaFilesRecord primary = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .limit(1)
                .fetchOne();
        if (primary != null) {
            Path pParent = rootPath.resolve(primary.getRelPath()).normalize().getParent();
            if (pParent != null && pParent.startsWith(rootPath)) {
                targetDir = pParent;
            }
        }
        Path finalPath = targetDir.resolve(safeName).normalize();
        if (!finalPath.startsWith(rootPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid target file name");
        }
        byte[] bytes = file.getBytes();
        HardlinkSafeWriter.writeSafely(finalPath, policy, tmp -> Files.write(tmp, bytes));
        FormatSniffer.DetectedFormat fmt = FormatSniffer.sniff(finalPath);
        if (fmt == FormatSniffer.DetectedFormat.UNKNOWN) {
            Files.deleteIfExists(finalPath);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported file format");
        }
        String rel = rootPath.relativize(finalPath).toString().replace('\\', '/');
        String slot = switch (fmt.slot()) {
            case COMIC -> "COMIC";
            case AUDIOBOOK -> "AUDIOBOOK";
            default -> "EBOOK";
        };
        String normalizedRole = "SUPPLEMENTARY".equalsIgnoreCase(role) ? "SUPPLEMENTARY" : "ALTERNATIVE";
        workUpsertService.upsertFileWork(
                work.getLibraryId(), roots.getFirst().getId(), workId, finalPath, rel, fmt, slot, normalizedRole, false,
                new eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata()
        );
        auditService.record(AuditAction.FILE_UPLOADED, "INFO", actor, "WORK", workId,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("role", normalizedRole, "fileName", safeName));
        return Map.of("attached", true, "workId", workId, "relPath", rel, "format", fmt.name());
    }

    private String sanitizeRelativePath(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String normalized = raw.replace('\\', '/').replaceAll("/+", "/").replaceFirst("^/+", "");
        String[] segments = normalized.split("/");
        List<String> clean = new ArrayList<>();
        for (String seg : segments) {
            String s = seg.trim();
            if (s.isEmpty() || s.equals(".") || s.equals("..")) continue;
            clean.add(s.replaceAll("[\\x00-\\x1F]", ""));
        }
        return String.join("/", clean);
    }
}
