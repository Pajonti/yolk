package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.UserLibraryAccess;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class LibraryService {

    public record LibraryRootView(
            String id,
            String path,
            String mediaSlot,
            boolean isDefault,
            String lastHealthStatus
    ) {}

    public record LibraryView(
            String id,
            String name,
            String mediaType,
            String organizationMode,
            String storagePolicy,
            String icon,
            String iconType,
            int displayOrder,
            String coverAspectRatio,
            boolean watchEnabled,
            String autoScanCron,
            String fileNamingPattern,
            List<String> allowedFormats,
            List<String> formatPriority,
            List<String> metadataPrecedence,
            String lastScanAt,
            long workCount,
            List<LibraryRootView> roots,
            List<String> assignedUserIds
    ) {}

    public record CreateRootInput(String path, String mediaSlot, Boolean isDefault) {}

    public record CreateLibraryInput(
            String name,
            String mediaType,
            String organizationMode,
            String storagePolicy,
            String icon,
            String coverAspectRatio,
            Boolean watchEnabled,
            String autoScanCron,
            String fileNamingPattern,
            List<String> allowedFormats,
            List<String> formatPriority,
            List<String> metadataPrecedence,
            List<CreateRootInput> roots,
            List<String> assignedUserIds
    ) {}

    public record DirectoryEntry(String name, String path, boolean directory, boolean readable) {}

    private static final Set<String> VALID_MEDIA_TYPES = Set.of("BOOK", "COMIC", "AUDIOBOOK", "PODCAST", "MIXED");
    private static final Set<String> VALID_ORG_MODES = Set.of("BOOK_PER_FILE", "BOOK_PER_FOLDER");
    private static final Set<String> VALID_SLOTS = Set.of("ANY", "EBOOK", "AUDIOBOOK");

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final YolkProperties properties;
    private final ObjectMapper objectMapper;

    public LibraryService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            YolkProperties properties,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public List<LibraryView> listAccessible(YolkPrincipal principal) {
        List<LibrariesRecord> all = readDsl.selectFrom(Libraries.LIBRARIES)
                .orderBy(Libraries.LIBRARIES.DISPLAY_ORDER.asc(), Libraries.LIBRARIES.NAME.asc())
                .fetch();
        if (principal == null || principal.isAdmin()) {
            return all.stream().map(r -> toView(readDsl, r)).toList();
        }
        Set<String> allowedIds = resolveAccessibleLibraryIds(principal);
        return all.stream()
                .filter(r -> allowedIds.contains(r.getId()))
                .map(r -> toView(readDsl, r))
                .toList();
    }

    public Set<String> resolveAccessibleLibraryIds(YolkPrincipal principal) {
        List<String> allIds = readDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .fetchInto(String.class);
        if (principal == null || principal.isAdmin()) {
            return new LinkedHashSet<>(allIds);
        }
        // Libraries that have explicit access assignments are private to assigned users
        Map<String, List<String>> assignmentsByLib = readDsl.selectFrom(UserLibraryAccess.USER_LIBRARY_ACCESS)
                .fetchGroups(UserLibraryAccess.USER_LIBRARY_ACCESS.LIBRARY_ID, UserLibraryAccess.USER_LIBRARY_ACCESS.USER_ID);
        Set<String> accessible = new LinkedHashSet<>();
        for (String libId : allIds) {
            List<String> assigned = assignmentsByLib.get(libId);
            if (assigned == null || assigned.isEmpty() || assigned.contains(principal.userId())) {
                accessible.add(libId);
            }
        }
        return accessible;
    }

    public Optional<LibraryView> getById(String id) {
        return Optional.ofNullable(readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(id))
                .fetchOne())
                .map(r -> toView(readDsl, r));
    }

    public Optional<LibrariesRecord> findRecord(String id) {
        return Optional.ofNullable(readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(id))
                .fetchOne());
    }

    public List<LibraryRootsRecord> listRoots(String libraryId) {
        return readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(libraryId))
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc(), LibraryRoots.LIBRARY_ROOTS.PATH.asc())
                .fetch();
    }

    @Transactional
    public LibraryView create(CreateLibraryInput input) {
        if (input == null || input.name() == null || input.name().isBlank()) {
            throw new IllegalArgumentException("Library name is required");
        }
        String mediaType = normalizeEnum(input.mediaType(), VALID_MEDIA_TYPES, "BOOK");
        String orgMode = normalizeEnum(input.organizationMode(), VALID_ORG_MODES, "BOOK_PER_FILE");
        HardlinkSafeWriter.StoragePolicy policy = parseStoragePolicy(input.storagePolicy());
        String now = Instant.now().toString();
        String id = UUID.randomUUID().toString();

        Integer maxOrder = writeDsl.select(org.jooq.impl.DSL.max(Libraries.LIBRARIES.DISPLAY_ORDER))
                .from(Libraries.LIBRARIES)
                .fetchOne(0, Integer.class);
        int nextOrder = (maxOrder == null ? 0 : maxOrder + 1);

        writeDsl.insertInto(Libraries.LIBRARIES)
                .set(Libraries.LIBRARIES.ID, id)
                .set(Libraries.LIBRARIES.NAME, input.name().trim())
                .set(Libraries.LIBRARIES.MEDIA_TYPE, mediaType)
                .set(Libraries.LIBRARIES.ORGANIZATION_MODE, orgMode)
                .set(Libraries.LIBRARIES.STORAGE_POLICY, policy.name())
                .set(Libraries.LIBRARIES.ICON, blankOrDefault(input.icon(), defaultIconFor(mediaType)))
                .set(Libraries.LIBRARIES.ICON_TYPE, "LUCIDE")
                .set(Libraries.LIBRARIES.DISPLAY_ORDER, nextOrder)
                .set(Libraries.LIBRARIES.COVER_ASPECT_RATIO, "AUDIOBOOK".equals(mediaType) || "PODCAST".equals(mediaType)
                        ? "SQUARE"
                        : blankOrDefault(input.coverAspectRatio(), "BOOK"))
                .set(Libraries.LIBRARIES.WATCH_ENABLED, input.watchEnabled() == null || input.watchEnabled() ? 1 : 0)
                .set(Libraries.LIBRARIES.AUTO_SCAN_CRON, input.autoScanCron())
                .set(Libraries.LIBRARIES.FILE_NAMING_PATTERN, input.fileNamingPattern())
                .set(Libraries.LIBRARIES.ALLOWED_FORMATS_JSON, writeJson(input.allowedFormats() == null ? List.of() : input.allowedFormats()))
                .set(Libraries.LIBRARIES.FORMAT_PRIORITY_JSON, writeJson(input.formatPriority() == null || input.formatPriority().isEmpty()
                        ? List.of("KEPUB", "EPUB", "AZW3", "MOBI", "PDF", "CBZ", "CBR", "CB7", "M4B", "OPUS", "MP3", "FLAC")
                        : input.formatPriority()))
                .set(Libraries.LIBRARIES.METADATA_PRECEDENCE_JSON, writeJson(input.metadataPrecedence() == null || input.metadataPrecedence().isEmpty()
                        ? List.of("sidecar_json", "opf_file", "embedded_tags", "nfo_file", "txt_files", "folder_structure")
                        : input.metadataPrecedence()))
                .set(Libraries.LIBRARIES.CREATED_AT, now)
                .set(Libraries.LIBRARIES.UPDATED_AT, now)
                .execute();

        if (input.roots() != null && !input.roots().isEmpty()) {
            replaceRootsOn(writeDsl, id, input.roots(), now);
        }
        if (input.assignedUserIds() != null) {
            replaceAssignedUsersOn(writeDsl, id, input.assignedUserIds(), now);
        }

        LibrariesRecord created = writeDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(id)).fetchOne();
        return toView(writeDsl, created);
    }

    @Transactional
    public LibraryView update(String id, CreateLibraryInput input) {
        LibrariesRecord existing = writeDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(id))
                .fetchOne();
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
        String now = Instant.now().toString();
        var upd = writeDsl.update(Libraries.LIBRARIES).set(Libraries.LIBRARIES.UPDATED_AT, now);
        if (input.name() != null && !input.name().isBlank()) {
            upd = upd.set(Libraries.LIBRARIES.NAME, input.name().trim());
        }
        if (input.storagePolicy() != null && !input.storagePolicy().isBlank()) {
            upd = upd.set(Libraries.LIBRARIES.STORAGE_POLICY, parseStoragePolicy(input.storagePolicy()).name());
        }
        if (input.icon() != null && !input.icon().isBlank()) {
            upd = upd.set(Libraries.LIBRARIES.ICON, input.icon().trim());
        }
        if (input.coverAspectRatio() != null && !input.coverAspectRatio().isBlank()) {
            upd = upd.set(Libraries.LIBRARIES.COVER_ASPECT_RATIO, input.coverAspectRatio().trim());
        }
        if (input.watchEnabled() != null) {
            upd = upd.set(Libraries.LIBRARIES.WATCH_ENABLED, input.watchEnabled() ? 1 : 0);
        }
        if (input.autoScanCron() != null) {
            upd = upd.set(Libraries.LIBRARIES.AUTO_SCAN_CRON, input.autoScanCron());
        }
        if (input.fileNamingPattern() != null) {
            upd = upd.set(Libraries.LIBRARIES.FILE_NAMING_PATTERN, input.fileNamingPattern());
        }
        if (input.allowedFormats() != null) {
            upd = upd.set(Libraries.LIBRARIES.ALLOWED_FORMATS_JSON, writeJson(input.allowedFormats()));
        }
        if (input.formatPriority() != null && !input.formatPriority().isEmpty()) {
            upd = upd.set(Libraries.LIBRARIES.FORMAT_PRIORITY_JSON, writeJson(input.formatPriority()));
        }
        if (input.metadataPrecedence() != null && !input.metadataPrecedence().isEmpty()) {
            upd = upd.set(Libraries.LIBRARIES.METADATA_PRECEDENCE_JSON, writeJson(input.metadataPrecedence()));
        }
        upd.where(Libraries.LIBRARIES.ID.eq(id)).execute();

        if (input.roots() != null) {
            replaceRootsOn(writeDsl, id, input.roots(), now);
        }
        if (input.assignedUserIds() != null) {
            replaceAssignedUsersOn(writeDsl, id, input.assignedUserIds(), now);
        }

        LibrariesRecord updated = writeDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(id)).fetchOne();
        return toView(writeDsl, updated);
    }

    @Transactional
    public void replaceAssignedUsers(String libraryId, List<String> userIds) {
        if (writeDsl.fetchExists(Libraries.LIBRARIES, Libraries.LIBRARIES.ID.eq(libraryId))) {
            replaceAssignedUsersOn(writeDsl, libraryId, userIds == null ? List.of() : userIds, Instant.now().toString());
        } else {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
    }

    @Transactional
    public void delete(String id) {
        int deleted = writeDsl.deleteFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(id)).execute();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
    }

    @Transactional
    public void touchLastScan(String libraryId) {
        String now = Instant.now().toString();
        writeDsl.update(Libraries.LIBRARIES)
                .set(Libraries.LIBRARIES.LAST_SCAN_AT, now)
                .set(Libraries.LIBRARIES.UPDATED_AT, now)
                .where(Libraries.LIBRARIES.ID.eq(libraryId))
                .execute();
    }

    /**
     * Confined server directory browser strictly limited to configured /libraries, /ingest and /downloads roots.
     */
    public List<DirectoryEntry> browseConfinedDirectory(String requestedPath) {
        List<Path> allowedBases = allowedBrowseBases();
        if (requestedPath == null || requestedPath.isBlank()) {
            List<DirectoryEntry> roots = new ArrayList<>();
            for (Path base : allowedBases) {
                roots.add(new DirectoryEntry(
                        base.getFileName() != null ? base.getFileName().toString() : base.toString(),
                        base.toString(),
                        Files.isDirectory(base),
                        Files.isReadable(base)
                ));
            }
            return roots;
        }

        Path target = Path.of(requestedPath).toAbsolutePath().normalize();
        if (Files.exists(target)) {
            try {
                target = target.toRealPath();
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot resolve directory path");
            }
        }
        boolean allowed = false;
        for (Path base : allowedBases) {
            Path resolvedBase = base;
            if (Files.exists(base)) {
                try {
                    resolvedBase = base.toRealPath();
                } catch (IOException ignored) {
                    // Use normalized path
                }
            }
            if (target.startsWith(resolvedBase)) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Path outside allowed library/ingest/downloads roots");
        }
        if (!Files.isDirectory(target)) {
            return List.of();
        }
        try (var stream = Files.list(target)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()))
                    .map(p -> new DirectoryEntry(p.getFileName().toString(), p.toString(), true, Files.isReadable(p)))
                    .toList();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to list directory: " + e.getMessage());
        }
    }

    public List<Path> allowedBrowseBases() {
        return List.of(
                Path.of(properties.librariesDir()).toAbsolutePath().normalize(),
                Path.of(properties.ingestDir()).toAbsolutePath().normalize(),
                Path.of(properties.downloadsDir()).toAbsolutePath().normalize()
        );
    }

    private void replaceRootsOn(DSLContext dsl, String libraryId, List<CreateRootInput> roots, String now) {
        dsl.deleteFrom(LibraryRoots.LIBRARY_ROOTS).where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(libraryId)).execute();
        boolean hasDefault = roots.stream().anyMatch(r -> Boolean.TRUE.equals(r.isDefault()));
        for (int i = 0; i < roots.size(); i++) {
            CreateRootInput r = roots.get(i);
            if (r.path() == null || r.path().isBlank()) {
                continue;
            }
            Path normalized = Path.of(r.path().trim()).toAbsolutePath().normalize();
            String slot = normalizeEnum(r.mediaSlot(), VALID_SLOTS, "ANY");
            boolean isDef = Boolean.TRUE.equals(r.isDefault()) || (!hasDefault && i == 0);
            String health = Files.isDirectory(normalized) && Files.isReadable(normalized) ? "OK" : "MISSING";
            dsl.insertInto(LibraryRoots.LIBRARY_ROOTS)
                    .set(LibraryRoots.LIBRARY_ROOTS.ID, UUID.randomUUID().toString())
                    .set(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID, libraryId)
                    .set(LibraryRoots.LIBRARY_ROOTS.PATH, normalized.toString())
                    .set(LibraryRoots.LIBRARY_ROOTS.MEDIA_SLOT, slot)
                    .set(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT, isDef ? 1 : 0)
                    .set(LibraryRoots.LIBRARY_ROOTS.LAST_HEALTH_STATUS, health)
                    .set(LibraryRoots.LIBRARY_ROOTS.CREATED_AT, now)
                    .execute();
        }
    }

    private void replaceAssignedUsersOn(DSLContext dsl, String libraryId, List<String> userIds, String now) {
        dsl.deleteFrom(UserLibraryAccess.USER_LIBRARY_ACCESS)
                .where(UserLibraryAccess.USER_LIBRARY_ACCESS.LIBRARY_ID.eq(libraryId))
                .execute();
        for (String uid : new LinkedHashSet<>(userIds)) {
            if (uid == null || uid.isBlank()) continue;
            dsl.insertInto(UserLibraryAccess.USER_LIBRARY_ACCESS)
                    .set(UserLibraryAccess.USER_LIBRARY_ACCESS.USER_ID, uid)
                    .set(UserLibraryAccess.USER_LIBRARY_ACCESS.LIBRARY_ID, libraryId)
                    .set(UserLibraryAccess.USER_LIBRARY_ACCESS.GRANTED_AT, now)
                    .execute();
        }
    }

    private LibraryView toView(DSLContext dsl, LibrariesRecord r) {
        List<LibraryRootView> roots = dsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(r.getId()))
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc(), LibraryRoots.LIBRARY_ROOTS.PATH.asc())
                .fetch(rr -> new LibraryRootView(
                        rr.getId(),
                        rr.getPath(),
                        rr.getMediaSlot(),
                        rr.getIsDefault() == 1,
                        rr.getLastHealthStatus()
                ));
        List<String> assignedUsers = dsl.select(UserLibraryAccess.USER_LIBRARY_ACCESS.USER_ID)
                .from(UserLibraryAccess.USER_LIBRARY_ACCESS)
                .where(UserLibraryAccess.USER_LIBRARY_ACCESS.LIBRARY_ID.eq(r.getId()))
                .fetchInto(String.class);
        Long count = dsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.LIBRARY_ID.eq(r.getId()).and(Works.WORKS.DELETED_AT.isNull()))
                .fetchOne(0, Long.class);

        return new LibraryView(
                r.getId(),
                r.getName(),
                r.getMediaType(),
                r.getOrganizationMode(),
                r.getStoragePolicy(),
                r.getIcon(),
                r.getIconType(),
                r.getDisplayOrder(),
                r.getCoverAspectRatio(),
                r.getWatchEnabled() == 1,
                r.getAutoScanCron(),
                r.getFileNamingPattern(),
                readStringList(r.getAllowedFormatsJson()),
                readStringList(r.getFormatPriorityJson()),
                readStringList(r.getMetadataPrecedenceJson()),
                r.getLastScanAt(),
                count == null ? 0L : count,
                roots,
                assignedUsers
        );
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String normalizeEnum(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String upper = raw.trim().toUpperCase();
        if (!allowed.contains(upper)) {
            throw new IllegalArgumentException("Unsupported value: " + raw + " (allowed: " + allowed + ")");
        }
        return upper;
    }

    private HardlinkSafeWriter.StoragePolicy parseStoragePolicy(String raw) {
        if (raw == null || raw.isBlank()) return HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE;
        return HardlinkSafeWriter.StoragePolicy.valueOf(raw.trim().toUpperCase());
    }

    private String defaultIconFor(String mediaType) {
        return switch (mediaType) {
            case "COMIC" -> "book-image";
            case "AUDIOBOOK" -> "headphones";
            case "PODCAST" -> "podcast";
            default -> "book-open";
        };
    }

    private String blankOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
