package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * PDF zero-copy RFC 7233 Byte-Range streaming and hardlink-safe annotated PDF save-back (REQ-09-02).
 */
@RestController
@RequestMapping("/api/v1/reader/pdf")
public class PdfStreamingController {

    private static final int MAX_SAVE_BYTES = 250 * 1024 * 1024;

    private final ReaderFileResolver fileResolver;
    private final DSLContext writeDsl;
    private final AuditService auditService;

    public PdfStreamingController(
            ReaderFileResolver fileResolver,
            @Qualifier("writeDsl") DSLContext writeDsl,
            AuditService auditService
    ) {
        this.fileResolver = fileResolver;
        this.writeDsl = writeDsl;
        this.auditService = auditService;
    }

    @GetMapping("/{fileId}")
    public ResponseEntity<ResourceRegion> streamPdf(
            @PathVariable String fileId,
            @RequestHeader HttpHeaders headers
    ) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        return EpubStreamingController.buildByteRangeResponse(
                resolved.diskPath(),
                resolved.file().getFileName(),
                headers,
                MediaType.APPLICATION_PDF_VALUE
        );
    }

    @PutMapping(value = "/{fileId}", consumes = {MediaType.APPLICATION_PDF_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Map<String, Object> saveAnnotatedPdf(
            @PathVariable String fileId,
            @RequestBody byte[] pdfBytes,
            HttpServletRequest req
    ) throws IOException {
        YolkPrincipal actor = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForWrite(actor, fileId);

        if (pdfBytes == null || pdfBytes.length < 8 || pdfBytes.length > MAX_SAVE_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid PDF payload size");
        }
        if (!(pdfBytes[0] == '%' && pdfBytes[1] == 'P' && pdfBytes[2] == 'D' && pdfBytes[3] == 'F' && pdfBytes[4] == '-')) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payload does not start with %PDF- signature");
        }

        HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());
        if (policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY; cannot save annotated PDF");
        }

        HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(
                resolved.diskPath(),
                policy,
                tmp -> Files.write(tmp, pdfBytes)
        );
        String newPartialMd5 = KoReaderPartialMd5.computePartialMd5(resolved.diskPath());
        String now = Instant.now().toString();

        writeDsl.update(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .where(MediaFiles.MEDIA_FILES.ID.eq(fileId))
                .execute();

        writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, fileId)
                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, resolved.work().getId())
                .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, "KOREADER_MD5")
                .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, newPartialMd5)
                .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, now)
                .execute();

        auditService.record(AuditAction.WORK_UPDATED, "INFO", actor, "MEDIA_FILE", fileId,
                req.getRemoteAddr(), req.getHeader("User-Agent"),
                Map.of("action", "SAVE_ANNOTATED_PDF", "sizeBytes", wr.sizeBytes(), "brokeHardlink", wr.brokeHardlink()));

        return Map.of(
                "fileId", fileId,
                "sizeBytes", wr.sizeBytes(),
                "brokeHardlink", wr.brokeHardlink(),
                "koreaderMd5", newPartialMd5
        );
    }
}
