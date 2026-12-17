package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves media_files rows to confined on-disk Paths while enforcing CatalogSecurityScope and permissions.
 */
@Component
public class ReaderFileResolver {

    public record ResolvedMediaFile(
            MediaFilesRecord file,
            WorksRecord work,
            LibrariesRecord library,
            Path diskPath
    ) {}

    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;

    public ReaderFileResolver(@Qualifier("readDsl") DSLContext readDsl, CatalogSecurityScope securityScope) {
        this.readDsl = readDsl;
        this.securityScope = securityScope;
    }

    public ResolvedMediaFile resolveForRead(YolkPrincipal principal, String fileId) {
        if (!principal.has(Permission.CAN_READ) && !principal.has(Permission.CAN_DOWNLOAD)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_READ permission");
        }
        return resolveInternal(principal, fileId);
    }

    public ResolvedMediaFile resolveForListen(YolkPrincipal principal, String fileId) {
        if (!principal.has(Permission.CAN_LISTEN) && !principal.has(Permission.CAN_READ) && !principal.has(Permission.CAN_DOWNLOAD)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_LISTEN permission");
        }
        return resolveInternal(principal, fileId);
    }

    public ResolvedMediaFile resolveForWrite(YolkPrincipal principal, String fileId) {
        if (!principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA permission");
        }
        return resolveInternal(principal, fileId);
    }

    public void assertWorkVisible(YolkPrincipal principal, String workId) {
        boolean visible = readDsl.fetchExists(
                readDsl.selectOne().from(Works.WORKS)
                        .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal)))
        );
        if (!visible) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
    }

    public HardlinkSafeWriter.StoragePolicy storagePolicy(LibrariesRecord lib) {
        if (lib == null || lib.getStoragePolicy() == null) {
            return HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE;
        }
        try {
            return HardlinkSafeWriter.StoragePolicy.valueOf(lib.getStoragePolicy().toUpperCase());
        } catch (IllegalArgumentException e) {
            return HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE;
        }
    }

    private ResolvedMediaFile resolveInternal(YolkPrincipal principal, String fileId) {
        MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.ID.eq(fileId))
                .fetchOne();
        if (mf == null || mf.getIsMissing() == 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Media file not found");
        }
        WorksRecord work = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(mf.getWorkId()).and(securityScope.visibleWorksCondition(principal)))
                .fetchOne();
        if (work == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found or forbidden");
        }
        LibrariesRecord lib = readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(work.getLibraryId()))
                .fetchOne();
        if (lib == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
        if (work.getLibraryRootId() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No library root bound to work");
        }
        LibraryRootsRecord root = readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(work.getLibraryRootId()))
                .fetchOne();
        if (root == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library root missing");
        }
        Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
        Path filePath = rootPath.resolve(mf.getRelPath()).normalize();
        if (!filePath.startsWith(rootPath)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Path outside library root");
        }
        boolean expectDir = mf.getIsFolderBased() != null && mf.getIsFolderBased() == 1;
        if (expectDir ? !Files.isDirectory(filePath) : !Files.isRegularFile(filePath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File missing on disk");
        }
        return new ResolvedMediaFile(mf, work, lib, filePath);
    }
}
