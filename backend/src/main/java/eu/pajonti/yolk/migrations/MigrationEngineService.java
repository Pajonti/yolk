package eu.pajonti.yolk.migrations;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.duplicates.DuplicateDetectionService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.jooq.tables.Blocklist;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.DownloadClients;
import eu.pajonti.yolk.jooq.tables.Indexers;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.MigrationRuns;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.Podcasts;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.Shelves;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.UnmatchedUnits;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MigrationRunsRecord;
import eu.pajonti.yolk.jooq.tables.records.UnmatchedUnitsRecord;
import eu.pajonti.yolk.jooq.tables.records.UserWorkProgressRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Complete Reversible External Migration Suite (REQ-02-05):
 * 1. Calibre metadata.db (read-only SQLite, incl. custom_columns -> custom_field_defs + covers + files)
 * 2. Audiobookshelf REST API (SsrfGuard SERVICE + path remapping + books/podcasts/progress)
 * 3. Readarr readarr.db (read-only SQLite: monitored authors, indexers, download clients, blocklist)
 * 4. Grimmory / BookLore JSON export (works, shelves, progress, notes)
 * 5. Goodreads CSV (2-phase Preview -> Commit, UTF-8 BOM, ="ISBN" cleanup, shelf filters)
 * 6. Authors CSV & Unmatched Units Adoption with instant Rollback/Undo via migration_provenance.
 */
@Service
public class MigrationEngineService {

    public record MigrationRunView(
            String id,
            String sourceType,
            String status,
            String targetLibraryId,
            String sourceLabel,
            Map<String, Object> preview,
            Map<String, Object> stats,
            String errorMessage,
            String startedAt,
            String finishedAt,
            String rolledBackAt,
            String createdAt
    ) {}

    public record CalibreImportRequest(
            String metadataDbPath,
            String calibreLibraryDir,
            String targetLibraryId,
            Boolean importFiles,
            Boolean importCovers,
            Boolean importCustomColumns,
            Boolean dryRun
    ) {}

    public record PathRemap(String remotePrefix, String localPrefix) {}

    public record AudiobookshelfImportRequest(
            String baseUrl,
            String apiToken,
            String targetLibraryId,
            List<PathRemap> pathRemaps,
            Boolean importPodcasts,
            Boolean importProgress,
            Boolean dryRun
    ) {}

    public record ReadarrImportRequest(
            String readarrDbPath,
            Boolean importAuthors,
            Boolean importIndexers,
            Boolean importDownloadClients,
            Boolean importBlocklist,
            Boolean dryRun
    ) {}

    public record GrimmoryImportRequest(
            String targetLibraryId,
            String payloadJson,
            Boolean dryRun
    ) {}

    public record GoodreadsPreviewRequest(
            String targetLibraryId,
            String csvContent,
            List<String> includeShelves,
            List<String> excludeShelves,
            Boolean createMissingWorks
    ) {}

    public record GoodreadsCommitRequest(
            Boolean createMissingWorks,
            Boolean importShelves,
            Boolean importReviews
    ) {}

    public record AuthorsCsvImportRequest(
            String csvContent,
            String defaultMonitorMode,
            String defaultMediaMode
    ) {}

    public record UnmatchedUnitView(
            String id,
            String libraryId,
            String path,
            String mediaType,
            String guessedAuthor,
            String guessedTitle,
            String seriesHint,
            boolean ignored,
            String createdAt
    ) {}

    public record AdoptUnmatchedRequest(
            String title,
            String author,
            String seriesName,
            String seriesPosition
    ) {}

    public record AdoptUnmatchedResult(
            String runId,
            String unitId,
            String workId,
            String title
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final MigrationProvenanceRecorder provenance;
    private final WorkUpsertService workUpsert;
    private final CatalogService catalogService;
    private final CoverStorageService coverStorage;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public MigrationEngineService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            MigrationProvenanceRecorder provenance,
            WorkUpsertService workUpsert,
            CatalogService catalogService,
            CoverStorageService coverStorage,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.provenance = provenance;
        this.workUpsert = workUpsert;
        this.catalogService = catalogService;
        this.coverStorage = coverStorage;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    public List<MigrationRunView> listRuns(YolkPrincipal principal, int limit) {
        requireMigrationPermission(principal);
        int safe = Math.max(1, Math.min(100, limit));
        return readDsl.selectFrom(MigrationRuns.MIGRATION_RUNS)
                .orderBy(MigrationRuns.MIGRATION_RUNS.CREATED_AT.desc())
                .limit(safe)
                .fetch(this::toView);
    }

    // =========================================================================
    // 1. Calibre metadata.db (Read-Only SQLite + Custom Columns + Covers)
    // =========================================================================

    @Transactional
    public MigrationRunView importCalibre(YolkPrincipal principal, CalibreImportRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        if (req == null || req.metadataDbPath() == null || req.metadataDbPath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "metadataDbPath is required");
        }
        Path dbPath = Path.of(req.metadataDbPath().trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(dbPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Calibre metadata.db not found at: " + dbPath);
        }
        Path calibreDir = req.calibreLibraryDir() != null && !req.calibreLibraryDir().isBlank()
                ? Path.of(req.calibreLibraryDir().trim()).toAbsolutePath().normalize()
                : dbPath.getParent();

        boolean dryRun = Boolean.TRUE.equals(req.dryRun());
        boolean importCovers = req.importCovers() == null || req.importCovers();
        boolean importFiles = Boolean.TRUE.equals(req.importFiles());
        boolean importCustom = req.importCustomColumns() == null || req.importCustomColumns();
        String targetLibId = resolveLibraryId(req.targetLibraryId());
        LibraryRootsRecord defaultRoot = firstRootForLibrary(targetLibId);

        String runId = createRunRow("CALIBRE_DB", dryRun ? "PREVIEW" : "RUNNING", targetLibId,
                dbPath.getFileName().toString(), Map.of("dbPath", dbPath.toString(), "dryRun", dryRun), principal.userId());
        var session = provenance.startSession(runId);

        int booksFound = 0, booksCreated = 0, customFieldsCreated = 0, customValuesCreated = 0, coversImported = 0, filesCopied = 0;
        List<Map<String, Object>> sampleBooks = new ArrayList<>();
        String now = Instant.now().toString();

        try (Connection conn = openReadOnlySqlite(dbPath)) {
            // Inspect custom_columns table if present
            record CalibreCustomCol(int id, String label, String name, String datatype, boolean multiple) {}
            List<CalibreCustomCol> customCols = new ArrayList<>();
            Map<Integer, String> customColToFieldId = new HashMap<>();

            if (importCustom && sqliteTableExists(conn, "custom_columns")) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT id, label, name, datatype, is_multiple FROM custom_columns ORDER BY id");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        customCols.add(new CalibreCustomCol(
                                rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5) != 0));
                    }
                }
                if (!dryRun) {
                    for (var cc : customCols) {
                        String slug = sanitizeSlug("calibre_" + cc.label());
                        String existingFieldId = writeDsl.select(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID)
                                .from(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                                .where(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq(slug))
                                .fetchOneInto(String.class);
                        if (existingFieldId != null) {
                            customColToFieldId.put(cc.id(), existingFieldId);
                        } else {
                            String fid = UUID.randomUUID().toString();
                            String mappedType = mapCalibreDatatype(cc.datatype(), cc.multiple());
                            writeDsl.insertInto(CustomFieldDefs.CUSTOM_FIELD_DEFS)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID, fid)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG, slug)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.LABEL, cc.name() != null ? cc.name() : cc.label())
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.FIELD_TYPE, mappedType)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DESCRIPTION, "Imported from Calibre custom column #" + cc.label())
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.ENUM_OPTIONS_JSON, "[]")
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.SHOW_ON_CARD, 0)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.DISPLAY_ORDER, 0)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.CREATED_AT, now)
                                    .set(CustomFieldDefs.CUSTOM_FIELD_DEFS.UPDATED_AT, now)
                                    .execute();
                            session.recordCreated("CUSTOM_FIELD_DEF", fid);
                            customColToFieldId.put(cc.id(), fid);
                            customFieldsCreated++;
                        }
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, title, pubdate, path, isbn, series_index, has_cover FROM books ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    booksFound++;
                    int cBookId = rs.getInt("id");
                    String title = rs.getString("title");
                    String pubdate = rs.getString("pubdate");
                    String relBookDir = rs.getString("path");
                    String isbn = rs.getString("isbn");
                    double seriesIdx = rs.getDouble("series_index");
                    boolean hasCover = rs.getInt("has_cover") != 0;

                    List<String> authors = querySingleStrings(conn,
                            "SELECT a.name FROM authors a JOIN books_authors_link l ON l.author = a.id WHERE l.book = ? ORDER BY l.id", cBookId);
                    String seriesName = queryFirstString(conn,
                            "SELECT s.name FROM series s JOIN books_series_link l ON l.series = s.id WHERE l.book = ? LIMIT 1", cBookId);
                    String publisher = queryFirstString(conn,
                            "SELECT p.name FROM publishers p JOIN books_publishers_link l ON l.publisher = p.id WHERE l.book = ? LIMIT 1", cBookId);
                    String lang = queryFirstString(conn,
                            "SELECT lg.lang_code FROM languages lg JOIN books_languages_link l ON l.lang_code = lg.id WHERE l.book = ? LIMIT 1", cBookId);
                    String comment = sqliteTableExists(conn, "comments")
                            ? queryFirstString(conn, "SELECT text FROM comments WHERE book = ? LIMIT 1", cBookId) : null;
                    List<String> tags = sqliteTableExists(conn, "tags")
                            ? querySingleStrings(conn, "SELECT t.name FROM tags t JOIN books_tags_link l ON l.tag = t.id WHERE l.book = ?", cBookId) : List.of();
                    Double rating = sqliteTableExists(conn, "ratings")
                            ? queryCalibreRating(conn, cBookId) : null;

                    if (sampleBooks.size() < 20) {
                        sampleBooks.add(Map.of("calibreId", cBookId, "title", title == null ? "" : title,
                                "authors", authors, "series", seriesName == null ? "" : seriesName));
                    }
                    if (dryRun) {
                        continue;
                    }

                    String workId = UUID.randomUUID().toString();
                    Integer year = extractYear(pubdate);
                    String cleanTitle = TextNormalizer.toCanonicalNfc(title != null ? title : "Untitled");
                    writeDsl.insertInto(Works.WORKS)
                            .set(Works.WORKS.ID, workId)
                            .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                            .set(Works.WORKS.LIBRARY_ID, targetLibId)
                            .set(Works.WORKS.LIBRARY_ROOT_ID, defaultRoot != null ? defaultRoot.getId() : null)
                            .set(Works.WORKS.MEDIA_MODE, "EBOOK")
                            .set(Works.WORKS.IS_PHYSICAL, importFiles ? 0 : 1)
                            .set(Works.WORKS.TITLE, cleanTitle)
                            .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(cleanTitle))
                            .set(Works.WORKS.DESCRIPTION, comment)
                            .set(Works.WORKS.PUBLISHER, publisher)
                            .set(Works.WORKS.PUBLISHED_DATE, pubdate)
                            .set(Works.WORKS.PUBLISHED_YEAR, year)
                            .set(Works.WORKS.LANGUAGE, normalizeLang2(lang))
                            .set(Works.WORKS.IS_MISSING, 0)
                            .set(Works.WORKS.ADDED_AT, now)
                            .set(Works.WORKS.UPDATED_AT, now)
                            .execute();
                    session.recordCreated("WORK", workId);
                    booksCreated++;

                    int aOrder = 0;
                    for (String a : authors) {
                        linkContributorWithProvenance(session, workId, a, "AUTHOR", "AUTHOR", aOrder++, now);
                    }
                    if (seriesName != null && !seriesName.isBlank()) {
                        String posStr = seriesIdx == Math.floor(seriesIdx) ? String.valueOf((long) seriesIdx) : String.valueOf(seriesIdx);
                        linkSeriesWithProvenance(session, workId, seriesName, posStr, seriesIdx, now);
                    }
                    for (String tag : tags) {
                        linkTaxonomyWithProvenance(session, workId, "TAG", tag, now);
                    }
                    if (isbn != null && !isbn.isBlank()) {
                        String normIsbn = DuplicateDetectionService.normalizeIsbnTo13(isbn);
                        workUpsert.upsertIdentifierOn(writeDsl, workId, normIsbn.length() == 13 ? "isbn13" : "isbn10",
                                normIsbn.isEmpty() ? isbn : normIsbn, now);
                    }
                    if (sqliteTableExists(conn, "identifiers")) {
                        try (PreparedStatement ips = conn.prepareStatement("SELECT type, val FROM identifiers WHERE book = ?")) {
                            ips.setInt(1, cBookId);
                            try (ResultSet irs = ips.executeQuery()) {
                                while (irs.next()) {
                                    String t = irs.getString(1);
                                    String v = irs.getString(2);
                                    if (t != null && v != null) {
                                        workUpsert.upsertIdentifierOn(writeDsl, workId, t.toLowerCase(Locale.ROOT), v, now);
                                    }
                                }
                            }
                        }
                    }

                    if (rating != null && rating > 0) {
                        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNSET")
                                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, 0.0)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                                .onConflictDoNothing()
                                .execute();
                        session.recordCreated("PROGRESS", principal.userId() + "::" + workId);
                    }

                    // Import Calibre custom column values for this book
                    for (var cc : customCols) {
                        String fieldId = customColToFieldId.get(cc.id());
                        if (fieldId == null) continue;
                        List<String> vals = readCalibreCustomColumnValues(conn, cc.id(), cBookId);
                        if (!vals.isEmpty()) {
                            String joined = String.join(", ", vals);
                            Double numVal = parseNullableDouble(vals.getFirst());
                            Integer boolVal = ("bool".equalsIgnoreCase(cc.datatype()))
                                    ? ("1".equals(vals.getFirst()) || "true".equalsIgnoreCase(vals.getFirst()) ? 1 : 0)
                                    : null;
                            writeDsl.insertInto(WorkCustomValues.WORK_CUSTOM_VALUES)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID, workId)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID, fieldId)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_TEXT, joined)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_NUM, numVal)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_BOOL, boolVal)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.VALUE_JSON, cc.multiple() ? writeJson(vals) : null)
                                    .set(WorkCustomValues.WORK_CUSTOM_VALUES.UPDATED_AT, now)
                                    .onConflictDoNothing()
                                    .execute();
                            session.recordCreated("CUSTOM_FIELD_VALUE", workId + "::" + fieldId);
                            customValuesCreated++;
                        }
                    }

                    // Import cover.jpg if available
                    if (importCovers && hasCover && relBookDir != null && calibreDir != null) {
                        Path coverFile = calibreDir.resolve(relBookDir).resolve("cover.jpg").normalize();
                        if (coverFile.startsWith(calibreDir) && Files.isRegularFile(coverFile)) {
                            try {
                                var stored = coverStorage.storeCoverBytes(workId, CoverStorageService.CoverSlot.BOOK, Files.readAllBytes(coverFile));
                                writeDsl.update(Works.WORKS)
                                        .set(Works.WORKS.BOOK_COVER_PATH, stored.relativePath())
                                        .set(Works.WORKS.BOOK_COVER_HASH, stored.hash())
                                        .where(Works.WORKS.ID.eq(workId))
                                        .execute();
                                coversImported++;
                            } catch (Exception ignored) {
                            }
                        }
                    }

                    // Copy ebook data files if requested & present on disk
                    if (importFiles && relBookDir != null && defaultRoot != null && sqliteTableExists(conn, "data")) {
                        Path rootPath = Path.of(defaultRoot.getPath()).toAbsolutePath().normalize();
                        try (PreparedStatement dps = conn.prepareStatement("SELECT format, name FROM data WHERE book = ?")) {
                            dps.setInt(1, cBookId);
                            try (ResultSet drs = dps.executeQuery()) {
                                boolean primary = true;
                                while (drs.next()) {
                                    String fmt = drs.getString(1).toUpperCase(Locale.ROOT);
                                    String base = drs.getString(2);
                                    String ext = "." + fmt.toLowerCase(Locale.ROOT);
                                    Path srcFile = calibreDir.resolve(relBookDir).resolve(base + ext).normalize();
                                    if (srcFile.startsWith(calibreDir) && Files.isRegularFile(srcFile)) {
                                        String relDst = "calibre_import/" + workId.substring(0, 8) + "_" + base + ext;
                                        Path dst = rootPath.resolve(relDst).normalize();
                                        Files.createDirectories(dst.getParent());
                                        Files.copy(srcFile, dst, StandardCopyOption.REPLACE_EXISTING);
                                        String mfId = UUID.randomUUID().toString();
                                        writeDsl.insertInto(MediaFiles.MEDIA_FILES)
                                                .set(MediaFiles.MEDIA_FILES.ID, mfId)
                                                .set(MediaFiles.MEDIA_FILES.WORK_ID, workId)
                                                .set(MediaFiles.MEDIA_FILES.SLOT, "EBOOK")
                                                .set(MediaFiles.MEDIA_FILES.ROLE, primary ? "PRIMARY" : "ALTERNATIVE")
                                                .set(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED, 0)
                                                .set(MediaFiles.MEDIA_FILES.FILE_TYPE, fmt)
                                                .set(MediaFiles.MEDIA_FILES.EXTENSION, ext)
                                                .set(MediaFiles.MEDIA_FILES.REL_PATH, relDst)
                                                .set(MediaFiles.MEDIA_FILES.FILE_NAME, dst.getFileName().toString())
                                                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, Files.size(dst))
                                                .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                                                .set(MediaFiles.MEDIA_FILES.ADDED_AT, now)
                                                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                                                .execute();
                                        session.recordCreated("MEDIA_FILE", mfId);
                                        primary = false;
                                        filesCopied++;
                                    }
                                }
                            }
                        }
                    }

                    workUpsert.refreshFtsSummaryColumnsOn(writeDsl, workId);
                }
            }

            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("booksFound", booksFound);
            stats.put("booksCreated", booksCreated);
            stats.put("customColumnsDetected", customCols.size());
            stats.put("customFieldsCreated", customFieldsCreated);
            stats.put("customValuesCreated", customValuesCreated);
            stats.put("coversImported", coversImported);
            stats.put("filesCopied", filesCopied);

            finishRun(runId, dryRun ? "PREVIEW" : "COMPLETED", Map.of("sampleBooks", sampleBooks, "customColumns", customCols.size()), stats, null);
            if (!dryRun) {
                catalogService.invalidateMagicShelfCachesOn(writeDsl);
                audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
            }
            return loadRunOnWrite(runId);
        } catch (Exception e) {
            finishRun(runId, "FAILED", Map.of(), Map.of(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Calibre migration failed: " + e.getMessage());
        }
    }

    // =========================================================================
    // 2. Audiobookshelf REST API Importer (SsrfGuard SERVICE + Path Remapping)
    // =========================================================================

    @Transactional
    public MigrationRunView importAudiobookshelf(YolkPrincipal principal, AudiobookshelfImportRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        if (req == null || req.baseUrl() == null || req.baseUrl().isBlank() || req.apiToken() == null || req.apiToken().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "baseUrl and apiToken are required");
        }
        String baseUrl = req.baseUrl().trim().replaceAll("/+$", "");
        ssrfGuard.validateUri(URI.create(baseUrl), SsrfGuard.Policy.SERVICE);

        boolean dryRun = Boolean.TRUE.equals(req.dryRun());
        String targetLibId = resolveLibraryId(req.targetLibraryId());
        String runId = createRunRow("AUDIOBOOKSHELF_API", dryRun ? "PREVIEW" : "RUNNING", targetLibId,
                baseUrl, Map.of("baseUrl", baseUrl, "dryRun", dryRun), principal.userId());
        var session = provenance.startSession(runId);
        String now = Instant.now().toString();

        try {
            JsonNode libsResp = absGetJson(baseUrl + "/api/libraries", req.apiToken());
            JsonNode libsNode = libsResp.has("libraries") ? libsResp.path("libraries") : libsResp;

            // Optional user progress map by libraryItemId
            Map<String, JsonNode> progressByItemId = new HashMap<>();
            if (req.importProgress() == null || req.importProgress()) {
                try {
                    JsonNode me = absGetJson(baseUrl + "/api/me", req.apiToken());
                    for (JsonNode mp : me.path("mediaProgress")) {
                        String itemId = mp.path("libraryItemId").asText("");
                        if (!itemId.isEmpty()) progressByItemId.put(itemId, mp);
                    }
                } catch (Exception ignored) {
                }
            }

            int itemsScanned = 0, worksCreated = 0, podcastsCreated = 0, progressImported = 0;
            for (JsonNode lib : libsNode) {
                String absLibId = lib.path("id").asText("");
                String mediaType = lib.path("mediaType").asText("book");
                if (absLibId.isEmpty()) continue;

                JsonNode itemsResp = absGetJson(baseUrl + "/api/libraries/" + absLibId + "/items?limit=500", req.apiToken());
                JsonNode results = itemsResp.has("results") ? itemsResp.path("results") : itemsResp;
                for (JsonNode item : results) {
                    itemsScanned++;
                    if (dryRun) continue;

                    String absItemId = item.path("id").asText("");
                    String itemPath = applyPathRemaps(item.path("path").asText(""), req.pathRemaps());
                    JsonNode meta = item.path("media").path("metadata");
                    String title = meta.path("title").asText(item.path("relPath").asText("Untitled"));
                    String author = meta.path("authorName").asText(meta.path("author").asText(""));
                    String desc = meta.path("description").asText(null);

                    if ("podcast".equalsIgnoreCase(mediaType) && (req.importPodcasts() == null || req.importPodcasts())) {
                        String feedUrl = meta.path("feedUrl").asText("https://abs.local/podcast/" + absItemId);
                        String podId = UUID.randomUUID().toString();
                        writeDsl.insertInto(Podcasts.PODCASTS)
                                .set(Podcasts.PODCASTS.ID, podId)
                                .set(Podcasts.PODCASTS.LIBRARY_ID, targetLibId)
                                .set(Podcasts.PODCASTS.REL_PATH, itemPath.isBlank() ? "podcasts/" + podId : itemPath)
                                .set(Podcasts.PODCASTS.TITLE, TextNormalizer.toCanonicalNfc(title))
                                .set(Podcasts.PODCASTS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                                .set(Podcasts.PODCASTS.AUTHOR, author.isBlank() ? null : author)
                                .set(Podcasts.PODCASTS.DESCRIPTION, desc)
                                .set(Podcasts.PODCASTS.FEED_URL, feedUrl)
                                .set(Podcasts.PODCASTS.ADDED_AT, now)
                                .set(Podcasts.PODCASTS.UPDATED_AT, now)
                                .onConflictDoNothing()
                                .execute();
                        session.recordCreated("PODCAST", podId);
                        podcastsCreated++;
                    } else {
                        String workId = UUID.randomUUID().toString();
                        double duration = item.path("media").path("duration").asDouble(0.0);
                        writeDsl.insertInto(Works.WORKS)
                                .set(Works.WORKS.ID, workId)
                                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                                .set(Works.WORKS.LIBRARY_ID, targetLibId)
                                .set(Works.WORKS.MEDIA_MODE, duration > 0 ? "AUDIOBOOK" : "EBOOK")
                                .set(Works.WORKS.IS_PHYSICAL, 0)
                                .set(Works.WORKS.TITLE, TextNormalizer.toCanonicalNfc(title))
                                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                                .set(Works.WORKS.DESCRIPTION, desc)
                                .set(Works.WORKS.PUBLISHER, meta.path("publisher").asText(null))
                                .set(Works.WORKS.PUBLISHED_YEAR, extractYear(meta.path("publishedYear").asText(null)))
                                .set(Works.WORKS.LANGUAGE, normalizeLang2(meta.path("language").asText(null)))
                                .set(Works.WORKS.DURATION_SECONDS, duration > 0 ? duration : null)
                                .set(Works.WORKS.IS_MISSING, 0)
                                .set(Works.WORKS.ADDED_AT, now)
                                .set(Works.WORKS.UPDATED_AT, now)
                                .execute();
                        session.recordCreated("WORK", workId);
                        worksCreated++;

                        if (!author.isBlank()) {
                            linkContributorWithProvenance(session, workId, author, "AUTHOR", "AUTHOR", 0, now);
                        }
                        if (!absItemId.isEmpty()) {
                            workUpsert.upsertIdentifierOn(writeDsl, workId, "audiobookshelf", absItemId, now);
                        }
                        workUpsert.refreshFtsSummaryColumnsOn(writeDsl, workId);

                        JsonNode mp = progressByItemId.get(absItemId);
                        if (mp != null) {
                            double pct = Math.min(100.0, Math.max(0.0, mp.path("progress").asDouble(0.0) * 100.0));
                            boolean finished = mp.path("isFinished").asBoolean(false);
                            writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                                    .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                                    .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                                    .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, finished ? "READ" : (pct > 0 ? "READING" : "UNREAD"))
                                    .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, finished ? 100.0 : pct)
                                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                                    .onConflictDoNothing()
                                    .execute();
                            session.recordCreated("PROGRESS", principal.userId() + "::" + workId);
                            progressImported++;
                        }
                    }
                }
            }

            Map<String, Object> stats = Map.of(
                    "itemsScanned", itemsScanned,
                    "worksCreated", worksCreated,
                    "podcastsCreated", podcastsCreated,
                    "progressImported", progressImported
            );
            finishRun(runId, dryRun ? "PREVIEW" : "COMPLETED", stats, stats, null);
            if (!dryRun) {
                catalogService.invalidateMagicShelfCachesOn(writeDsl);
                audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
            }
            return loadRunOnWrite(runId);
        } catch (Exception e) {
            finishRun(runId, "FAILED", Map.of(), Map.of(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Audiobookshelf migration failed: " + e.getMessage());
        }
    }

    // =========================================================================
    // 3. Readarr readarr.db (Read-Only SQLite: Authors, Indexers, DL Clients, Blocklist)
    // =========================================================================

    @Transactional
    public MigrationRunView importReadarr(YolkPrincipal principal, ReadarrImportRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        if (req == null || req.readarrDbPath() == null || req.readarrDbPath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "readarrDbPath is required");
        }
        Path dbPath = Path.of(req.readarrDbPath().trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(dbPath)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Readarr DB not found at: " + dbPath);
        }
        boolean dryRun = Boolean.TRUE.equals(req.dryRun());
        String runId = createRunRow("READARR_DB", dryRun ? "PREVIEW" : "RUNNING", null,
                dbPath.getFileName().toString(), Map.of("dbPath", dbPath.toString(), "dryRun", dryRun), principal.userId());
        var session = provenance.startSession(runId);
        String now = Instant.now().toString();

        int authorsImported = 0, indexersImported = 0, clientsImported = 0, blocklistImported = 0;

        try (Connection conn = openReadOnlySqlite(dbPath)) {
            // 1. Authors / AuthorMetadata
            if ((req.importAuthors() == null || req.importAuthors()) && sqliteTableExists(conn, "AuthorMetadata")) {
                String sql = sqliteTableExists(conn, "Authors")
                        ? "SELECT m.Name, m.Overview, COALESCE(a.Monitored, 1) FROM AuthorMetadata m LEFT JOIN Authors a ON a.AuthorMetadataId = m.Id"
                        : "SELECT Name, Overview, 1 FROM AuthorMetadata";
                try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String bio = rs.getString(2);
                        boolean monitored = rs.getInt(3) != 0;
                        if (name == null || name.isBlank()) continue;
                        authorsImported++;
                        if (dryRun) continue;
                        upsertMonitoredAuthorWithProvenance(session, name, bio, monitored ? "all" : "none", "EBOOK", now);
                    }
                }
            }

            // 2. Indexers
            if ((req.importIndexers() == null || req.importIndexers()) && sqliteTableExists(conn, "Indexers")) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT Name, Implementation, Settings, Priority, EnableRss, EnableAutomaticSearch, EnableInteractiveSearch FROM Indexers");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String impl = rs.getString(2) == null ? "" : rs.getString(2);
                        JsonNode settingsNode = parseJsonNode(rs.getString(3));
                        String baseUrl = settingsNode.path("baseUrl").asText("");
                        String apiKey = settingsNode.path("apiKey").asText("");
                        if (name == null || baseUrl.isBlank()) continue;
                        indexersImported++;
                        if (dryRun) continue;
                        String id = UUID.randomUUID().toString();
                        String proto = impl.toLowerCase(Locale.ROOT).contains("torznab") ? "TORZNAB" : "NEWZNAB";
                        writeDsl.insertInto(Indexers.INDEXERS)
                                .set(Indexers.INDEXERS.ID, id)
                                .set(Indexers.INDEXERS.NAME, name)
                                .set(Indexers.INDEXERS.PROTOCOL, proto)
                                .set(Indexers.INDEXERS.BASE_URL, baseUrl)
                                .set(Indexers.INDEXERS.API_KEY_ENC, apiKey.isBlank() ? null : crypto.encrypt(apiKey))
                                .set(Indexers.INDEXERS.PRIORITY, rs.getInt(4) > 0 ? rs.getInt(4) : 25)
                                .set(Indexers.INDEXERS.ENABLE_RSS, rs.getInt(5) != 0 ? 1 : 0)
                                .set(Indexers.INDEXERS.ENABLE_AUTOMATIC, rs.getInt(6) != 0 ? 1 : 0)
                                .set(Indexers.INDEXERS.ENABLE_INTERACTIVE, rs.getInt(7) != 0 ? 1 : 0)
                                .set(Indexers.INDEXERS.ENABLED, 1)
                                .set(Indexers.INDEXERS.CREATED_AT, now)
                                .set(Indexers.INDEXERS.UPDATED_AT, now)
                                .execute();
                        session.recordCreated("INDEXER", id);
                    }
                }
            }

            // 3. DownloadClients
            if ((req.importDownloadClients() == null || req.importDownloadClients()) && sqliteTableExists(conn, "DownloadClients")) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT Name, Implementation, Settings, Priority, Enable FROM DownloadClients");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String impl = rs.getString(2) == null ? "QBittorrent" : rs.getString(2);
                        JsonNode cfg = parseJsonNode(rs.getString(3));
                        String host = cfg.path("host").asText("localhost");
                        int port = cfg.path("port").asInt(8080);
                        boolean ssl = cfg.path("useSsl").asBoolean(false);
                        String user = cfg.path("username").asText(null);
                        String pass = cfg.path("password").asText("");
                        String apiKey = cfg.path("apiKey").asText("");
                        if (name == null || name.isBlank()) continue;
                        clientsImported++;
                        if (dryRun) continue;

                        String mappedType = mapReadarrClientType(impl);
                        String protocol = Set.of("SABNZBD", "NZBGET").contains(mappedType) ? "USENET" : "TORRENT";
                        String uniqueName = writeDsl.fetchExists(DownloadClients.DOWNLOAD_CLIENTS, DownloadClients.DOWNLOAD_CLIENTS.NAME.eq(name))
                                ? name + " (Readarr)" : name;
                        String id = UUID.randomUUID().toString();
                        writeDsl.insertInto(DownloadClients.DOWNLOAD_CLIENTS)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.ID, id)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.NAME, uniqueName)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.CLIENT_TYPE, mappedType)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.PROTOCOL, protocol)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.HOST, host)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.PORT, port)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.USE_SSL, ssl ? 1 : 0)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.USERNAME, user)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.PASSWORD_ENC, pass.isBlank() ? null : crypto.encrypt(pass))
                                .set(DownloadClients.DOWNLOAD_CLIENTS.API_KEY_ENC, apiKey.isBlank() ? null : crypto.encrypt(apiKey))
                                .set(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY, rs.getInt(4) > 0 ? rs.getInt(4) : 50)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLED, rs.getInt(5) != 0 ? 1 : 0)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.CREATED_AT, now)
                                .set(DownloadClients.DOWNLOAD_CLIENTS.UPDATED_AT, now)
                                .execute();
                        session.recordCreated("DOWNLOAD_CLIENT", id);
                    }
                }
            }

            // 4. Blocklist
            if ((req.importBlocklist() == null || req.importBlocklist()) && sqliteTableExists(conn, "Blocklist")) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT SourceTitle, Message FROM Blocklist");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String title = rs.getString(1);
                        String msg = rs.getString(2);
                        if (title == null || title.isBlank()) continue;
                        blocklistImported++;
                        if (dryRun) continue;
                        String id = UUID.randomUUID().toString();
                        writeDsl.insertInto(Blocklist.BLOCKLIST)
                                .set(Blocklist.BLOCKLIST.ID, id)
                                .set(Blocklist.BLOCKLIST.SCOPE, "RELEASE")
                                .set(Blocklist.BLOCKLIST.RELEASE_TITLE, title)
                                .set(Blocklist.BLOCKLIST.REASON, msg != null && !msg.isBlank() ? msg : "Imported from Readarr")
                                .set(Blocklist.BLOCKLIST.CREATED_AT, now)
                                .execute();
                        session.recordCreated("BLOCKLIST", id);
                    }
                }
            }

            Map<String, Object> stats = Map.of(
                    "authorsImported", authorsImported,
                    "indexersImported", indexersImported,
                    "downloadClientsImported", clientsImported,
                    "blocklistImported", blocklistImported
            );
            finishRun(runId, dryRun ? "PREVIEW" : "COMPLETED", stats, stats, null);
            if (!dryRun) {
                audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
            }
            return loadRunOnWrite(runId);
        } catch (Exception e) {
            finishRun(runId, "FAILED", Map.of(), Map.of(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Readarr migration failed: " + e.getMessage());
        }
    }

    // =========================================================================
    // 4. Grimmory / BookLore JSON Export Importer
    // =========================================================================

    @Transactional
    public MigrationRunView importGrimmoryJson(YolkPrincipal principal, GrimmoryImportRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        if (req == null || req.payloadJson() == null || req.payloadJson().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "payloadJson is required");
        }
        boolean dryRun = Boolean.TRUE.equals(req.dryRun());
        String targetLibId = resolveLibraryId(req.targetLibraryId());
        String runId = createRunRow("GRIMMORY_JSON", dryRun ? "PREVIEW" : "RUNNING", targetLibId,
                "Grimmory/BookLore JSON", Map.of("dryRun", dryRun), principal.userId());
        var session = provenance.startSession(runId);
        String now = Instant.now().toString();

        try {
            JsonNode root = objectMapper.readTree(req.payloadJson());
            JsonNode books = root.has("books") ? root.path("books") : root.path("works");
            JsonNode shelves = root.path("shelves");

            int worksCreated = 0, shelvesCreated = 0, progressImported = 0, notesCreated = 0;
            Map<String, String> shelfNameToId = new HashMap<>();

            if (shelves.isArray() && !dryRun) {
                for (JsonNode sh : shelves) {
                    String sName = sh.path("name").asText("").trim();
                    if (sName.isEmpty()) continue;
                    String sId = ensureShelfWithProvenance(session, principal.userId(), sName, now);
                    shelfNameToId.put(sName.toLowerCase(Locale.ROOT), sId);
                    shelvesCreated++;
                }
            }

            if (books.isArray()) {
                for (JsonNode b : books) {
                    String title = b.path("title").asText("").trim();
                    if (title.isEmpty()) continue;
                    if (dryRun) {
                        worksCreated++;
                        continue;
                    }
                    String workId = UUID.randomUUID().toString();
                    writeDsl.insertInto(Works.WORKS)
                            .set(Works.WORKS.ID, workId)
                            .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                            .set(Works.WORKS.LIBRARY_ID, targetLibId)
                            .set(Works.WORKS.MEDIA_MODE, "EBOOK")
                            .set(Works.WORKS.IS_PHYSICAL, 1)
                            .set(Works.WORKS.TITLE, TextNormalizer.toCanonicalNfc(title))
                            .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                            .set(Works.WORKS.DESCRIPTION, b.path("description").asText(null))
                            .set(Works.WORKS.PUBLISHER, b.path("publisher").asText(null))
                            .set(Works.WORKS.PUBLISHED_YEAR, b.has("publishedYear") && b.path("publishedYear").isInt() ? b.path("publishedYear").asInt() : null)
                            .set(Works.WORKS.LANGUAGE, normalizeLang2(b.path("language").asText(null)))
                            .set(Works.WORKS.IS_MISSING, 0)
                            .set(Works.WORKS.ADDED_AT, now)
                            .set(Works.WORKS.UPDATED_AT, now)
                            .execute();
                    session.recordCreated("WORK", workId);
                    worksCreated++;

                    int aOrder = 0;
                    for (JsonNode a : b.path("authors")) {
                        linkContributorWithProvenance(session, workId, a.asText(""), "AUTHOR", "AUTHOR", aOrder++, now);
                    }
                    if (!b.path("series").asText("").isBlank()) {
                        Double posNum = b.has("seriesNumber") && b.path("seriesNumber").isNumber() ? b.path("seriesNumber").asDouble() : null;
                        linkSeriesWithProvenance(session, workId, b.path("series").asText(), posNum == null ? null : String.valueOf(posNum), posNum, now);
                    }
                    for (JsonNode t : b.path("tags")) {
                        linkTaxonomyWithProvenance(session, workId, "TAG", t.asText(""), now);
                    }
                    if (!b.path("isbn").asText("").isBlank()) {
                        workUpsert.upsertIdentifierOn(writeDsl, workId, "isbn13", DuplicateDetectionService.normalizeIsbnTo13(b.path("isbn").asText()), now);
                    }
                    for (JsonNode shName : b.path("shelves")) {
                        String sn = shName.asText("").trim();
                        if (sn.isEmpty()) continue;
                        String sId = shelfNameToId.computeIfAbsent(sn.toLowerCase(Locale.ROOT),
                                k -> ensureShelfWithProvenance(session, principal.userId(), sn, now));
                        addShelfItemWithProvenance(session, sId, workId, now);
                    }

                    String readStatus = b.path("readStatus").asText("");
                    Double rating = b.has("rating") && b.path("rating").isNumber() ? b.path("rating").asDouble() : null;
                    Double pct = b.has("progressPercent") && b.path("progressPercent").isNumber() ? b.path("progressPercent").asDouble() : null;
                    if (!readStatus.isBlank() || rating != null || pct != null) {
                        upsertProgressWithProvenance(session, principal.userId(), workId,
                                readStatus.isBlank() ? "UNSET" : readStatus.toUpperCase(Locale.ROOT),
                                rating, pct != null ? pct : ("READ".equalsIgnoreCase(readStatus) ? 100.0 : 0.0), null, now);
                        progressImported++;
                    }
                    for (JsonNode note : b.path("notes")) {
                        String body = note.isTextual() ? note.asText() : note.path("content").asText("");
                        if (!body.isBlank()) {
                            String nid = UUID.randomUUID().toString();
                            writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, nid)
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, principal.userId())
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, workId)
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, "NOTE")
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, "PAGE")
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, "0")
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, body)
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                                    .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                                    .execute();
                            session.recordCreated("NOTEBOOK_ENTRY", nid);
                            notesCreated++;
                        }
                    }
                    workUpsert.refreshFtsSummaryColumnsOn(writeDsl, workId);
                }
            }

            Map<String, Object> stats = Map.of(
                    "worksCreated", worksCreated,
                    "shelvesCreated", shelvesCreated,
                    "progressImported", progressImported,
                    "notesCreated", notesCreated
            );
            finishRun(runId, dryRun ? "PREVIEW" : "COMPLETED", stats, stats, null);
            if (!dryRun) {
                catalogService.invalidateMagicShelfCachesOn(writeDsl);
                audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
            }
            return loadRunOnWrite(runId);
        } catch (Exception e) {
            finishRun(runId, "FAILED", Map.of(), Map.of(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Grimmory JSON import failed: " + e.getMessage());
        }
    }

    // =========================================================================
    // 5. Goodreads CSV (2-Phase Preview -> Commit, UTF-8 BOM, ="ISBN" cleanup)
    // =========================================================================

    @Transactional
    public MigrationRunView previewGoodreadsCsv(YolkPrincipal principal, GoodreadsPreviewRequest req) {
        requireMigrationPermission(principal);
        if (req == null || req.csvContent() == null || req.csvContent().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "csvContent is required");
        }
        String targetLibId = resolveLibraryId(req.targetLibraryId());
        List<Map<String, String>> rows = parseCsvWithHeader(req.csvContent());
        Set<String> include = normalizeLowerSet(req.includeShelves());
        Set<String> exclude = normalizeLowerSet(req.excludeShelves());

        List<Map<String, Object>> parsedItems = new ArrayList<>();
        int matchedExisting = 0;
        int unmatchedCount = 0;
        int filteredOut = 0;

        for (Map<String, String> r : rows) {
            String title = r.getOrDefault("Title", "").trim();
            if (title.isEmpty()) continue;
            String author = r.getOrDefault("Author", "").trim();
            String isbn13 = cleanGoodreadsIsbn(r.get("ISBN13"));
            String isbn10 = cleanGoodreadsIsbn(r.get("ISBN"));
            String exclusiveShelf = r.getOrDefault("Exclusive Shelf", "to-read").trim().toLowerCase(Locale.ROOT);
            String bookshelvesRaw = r.getOrDefault("Bookshelves", "").trim();

            if (!include.isEmpty() && !include.contains(exclusiveShelf)) {
                filteredOut++;
                continue;
            }
            if (exclude.contains(exclusiveShelf)) {
                filteredOut++;
                continue;
            }

            String matchedWorkId = findMatchingWorkId(isbn13, isbn10, title, author);
            if (matchedWorkId != null) matchedExisting++;
            else unmatchedCount++;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", title);
            item.put("author", author);
            item.put("isbn13", isbn13);
            item.put("isbn10", isbn10);
            item.put("exclusiveShelf", exclusiveShelf);
            item.put("bookshelves", bookshelvesRaw);
            item.put("rating", parseIntOrZero(r.get("My Rating")));
            item.put("dateRead", r.getOrDefault("Date Read", "").trim());
            item.put("review", r.getOrDefault("My Review", "").trim());
            item.put("year", extractYear(r.getOrDefault("Original Publication Year", r.get("Year Published"))));
            item.put("pageCount", parseIntOrNull(r.get("Number of Pages")));
            item.put("publisher", r.getOrDefault("Publisher", "").trim());
            item.put("matchedWorkId", matchedWorkId);
            parsedItems.add(item);
        }

        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("totalRows", rows.size());
        preview.put("eligibleRows", parsedItems.size());
        preview.put("filteredOut", filteredOut);
        preview.put("matchedExistingWorks", matchedExisting);
        preview.put("unmatchedRows", unmatchedCount);
        preview.put("items", parsedItems);

        String runId = createRunRow("GOODREADS_CSV", "PREVIEW", targetLibId, "goodreads_library_export.csv",
                Map.of("createMissingWorks", Boolean.TRUE.equals(req.createMissingWorks())), principal.userId());
        finishRun(runId, "PREVIEW", preview, Map.of("eligibleRows", parsedItems.size()), null);
        return loadRunOnWrite(runId);
    }

    @Transactional
    public MigrationRunView commitGoodreadsRun(YolkPrincipal principal, String runId, GoodreadsCommitRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        MigrationRunsRecord run = writeDsl.selectFrom(MigrationRuns.MIGRATION_RUNS)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .fetchOne();
        if (run == null || !"GOODREADS_CSV".equals(run.getSourceType())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Goodreads preview run not found");
        }
        if (!"PREVIEW".equals(run.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Migration run is not in PREVIEW state (current: " + run.getStatus() + ")");
        }

        Map<String, Object> preview = parseMap(run.getPreviewJson());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) preview.getOrDefault("items", List.of());
        Map<String, Object> opts = parseMap(run.getOptionsJson());
        boolean createMissing = req != null && req.createMissingWorks() != null
                ? req.createMissingWorks()
                : Boolean.TRUE.equals(opts.get("createMissingWorks"));
        boolean importShelves = req == null || req.importShelves() == null || req.importShelves();
        boolean importReviews = req == null || req.importReviews() == null || req.importReviews();

        String targetLibId = resolveLibraryId(run.getTargetLibraryId());
        var session = provenance.startSession(runId);
        String now = Instant.now().toString();

        int worksCreated = 0, progressUpdated = 0, shelvesAssigned = 0, reviewsImported = 0;

        for (Map<String, Object> item : items) {
            String workId = item.get("matchedWorkId") != null ? String.valueOf(item.get("matchedWorkId")) : null;
            String title = String.valueOf(item.getOrDefault("title", ""));
            String author = String.valueOf(item.getOrDefault("author", ""));
            String isbn13 = String.valueOf(item.getOrDefault("isbn13", ""));
            String isbn10 = String.valueOf(item.getOrDefault("isbn10", ""));

            if (workId == null) {
                if (!createMissing) continue;
                workId = UUID.randomUUID().toString();
                writeDsl.insertInto(Works.WORKS)
                        .set(Works.WORKS.ID, workId)
                        .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                        .set(Works.WORKS.LIBRARY_ID, targetLibId)
                        .set(Works.WORKS.MEDIA_MODE, "PHYSICAL")
                        .set(Works.WORKS.IS_PHYSICAL, 1)
                        .set(Works.WORKS.TITLE, TextNormalizer.toCanonicalNfc(title))
                        .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                        .set(Works.WORKS.PUBLISHER, blankToNull(String.valueOf(item.getOrDefault("publisher", ""))))
                        .set(Works.WORKS.PUBLISHED_YEAR, item.get("year") instanceof Number n ? n.intValue() : null)
                        .set(Works.WORKS.PAGE_COUNT, item.get("pageCount") instanceof Number n ? n.intValue() : null)
                        .set(Works.WORKS.IS_MISSING, 0)
                        .set(Works.WORKS.ADDED_AT, now)
                        .set(Works.WORKS.UPDATED_AT, now)
                        .execute();
                session.recordCreated("WORK", workId);
                worksCreated++;

                if (!author.isBlank()) {
                    linkContributorWithProvenance(session, workId, author, "AUTHOR", "AUTHOR", 0, now);
                }
                if (!isbn13.isBlank()) workUpsert.upsertIdentifierOn(writeDsl, workId, "isbn13", isbn13, now);
                if (!isbn10.isBlank()) workUpsert.upsertIdentifierOn(writeDsl, workId, "isbn10", isbn10, now);
                workUpsert.refreshFtsSummaryColumnsOn(writeDsl, workId);
            }

            String grShelf = String.valueOf(item.getOrDefault("exclusiveShelf", "to-read"));
            String readStatus = switch (grShelf) {
                case "read" -> "READ";
                case "currently-reading" -> "READING";
                default -> "UNREAD";
            };
            int ratingInt = item.get("rating") instanceof Number n ? n.intValue() : 0;
            Double rating = ratingInt > 0 ? (double) ratingInt : null;
            String dateRead = blankToNull(String.valueOf(item.getOrDefault("dateRead", "")).replace('/', '-'));

            upsertProgressWithProvenance(session, principal.userId(), workId, readStatus, rating,
                    "READ".equals(readStatus) ? 100.0 : 0.0, dateRead, now);
            progressUpdated++;

            if (importShelves) {
                String shelvesCsv = String.valueOf(item.getOrDefault("bookshelves", ""));
                for (String rawShelf : shelvesCsv.split(",")) {
                    String sn = rawShelf.trim();
                    if (sn.isEmpty() || Set.of("read", "currently-reading", "to-read").contains(sn.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    String shelfId = ensureShelfWithProvenance(session, principal.userId(), sn, now);
                    addShelfItemWithProvenance(session, shelfId, workId, now);
                    shelvesAssigned++;
                }
            }

            if (importReviews) {
                String rev = String.valueOf(item.getOrDefault("review", "")).trim();
                if (!rev.isEmpty()) {
                    String nid = UUID.randomUUID().toString();
                    writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, nid)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, principal.userId())
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, workId)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, "NOTE")
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, "PAGE")
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, "0")
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.TITLE, "Goodreads Review")
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, rev)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                            .execute();
                    session.recordCreated("NOTEBOOK_ENTRY", nid);
                    reviewsImported++;
                }
            }
        }

        Map<String, Object> stats = Map.of(
                "worksCreated", worksCreated,
                "progressUpdated", progressUpdated,
                "shelvesAssigned", shelvesAssigned,
                "reviewsImported", reviewsImported
        );
        finishRun(runId, "COMPLETED", preview, stats, null);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
        return loadRunOnWrite(runId);
    }

    // =========================================================================
    // 6. Authors CSV Importer & Unmatched Units Adoption (with Undo!)
    // =========================================================================

    @Transactional
    public MigrationRunView importAuthorsCsv(YolkPrincipal principal, AuthorsCsvImportRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        if (req == null || req.csvContent() == null || req.csvContent().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "csvContent is required");
        }
        String defaultMode = req.defaultMonitorMode() != null && !req.defaultMonitorMode().isBlank()
                ? req.defaultMonitorMode().trim() : "all";
        String defaultMedia = req.defaultMediaMode() != null && !req.defaultMediaMode().isBlank()
                ? req.defaultMediaMode().trim().toUpperCase(Locale.ROOT) : "EBOOK";

        String runId = createRunRow("AUTHORS_CSV", "RUNNING", null, "authors.csv", Map.of(), principal.userId());
        var session = provenance.startSession(runId);
        String now = Instant.now().toString();

        List<Map<String, String>> rows = parseCsvWithHeader(req.csvContent());
        int count = 0;
        for (Map<String, String> r : rows) {
            String name = r.getOrDefault("name", r.getOrDefault("Author", r.getOrDefault("Name", ""))).trim();
            if (name.isEmpty()) continue;
            String mode = r.getOrDefault("monitor_mode", r.getOrDefault("monitorMode", defaultMode)).trim();
            String media = r.getOrDefault("media_mode", r.getOrDefault("preferredMediaMode", defaultMedia)).trim().toUpperCase(Locale.ROOT);
            upsertMonitoredAuthorWithProvenance(session, name, null, mode.isEmpty() ? defaultMode : mode, media.isEmpty() ? defaultMedia : media, now);
            count++;
        }

        Map<String, Object> stats = Map.of("authorsProcessed", count);
        finishRun(runId, "COMPLETED", stats, stats, null);
        audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "MIGRATION_RUN", runId, ip, ua, stats);
        return loadRunOnWrite(runId);
    }

    public List<UnmatchedUnitView> listUnmatchedUnits(YolkPrincipal principal, String libraryId, boolean includeIgnored) {
        requireMigrationPermission(principal);
        org.jooq.Condition cond = org.jooq.impl.DSL.trueCondition();
        if (libraryId != null && !libraryId.isBlank()) {
            cond = cond.and(UnmatchedUnits.UNMATCHED_UNITS.LIBRARY_ID.eq(libraryId));
        }
        if (!includeIgnored) {
            cond = cond.and(UnmatchedUnits.UNMATCHED_UNITS.IS_IGNORED.eq(0));
        }
        return readDsl.selectFrom(UnmatchedUnits.UNMATCHED_UNITS)
                .where(cond)
                .orderBy(UnmatchedUnits.UNMATCHED_UNITS.CREATED_AT.desc())
                .fetch(r -> new UnmatchedUnitView(
                        r.getId(), r.getLibraryId(), r.getPath(), r.getMediaType(),
                        r.getGuessedAuthor(), r.getGuessedTitle(), r.getSeriesHint(),
                        r.getIsIgnored() != null && r.getIsIgnored() == 1, r.getCreatedAt()
                ));
    }

    @Transactional
    public AdoptUnmatchedResult adoptUnmatchedUnit(YolkPrincipal principal, String unitId, AdoptUnmatchedRequest req, String ip, String ua) {
        requireMigrationPermission(principal);
        UnmatchedUnitsRecord unit = writeDsl.selectFrom(UnmatchedUnits.UNMATCHED_UNITS)
                .where(UnmatchedUnits.UNMATCHED_UNITS.ID.eq(unitId))
                .fetchOne();
        if (unit == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unmatched unit not found");
        }

        String now = Instant.now().toString();
        String title = req != null && req.title() != null && !req.title().isBlank()
                ? TextNormalizer.toCanonicalNfc(req.title())
                : (unit.getGuessedTitle() != null ? unit.getGuessedTitle() : Path.of(unit.getPath()).getFileName().toString());
        String author = req != null && req.author() != null && !req.author().isBlank()
                ? req.author().trim() : unit.getGuessedAuthor();

        String runId = createRunRow("UNMATCHED_ADOPTION", "RUNNING", unit.getLibraryId(), unit.getPath(), Map.of("unitId", unitId), principal.userId());
        var session = provenance.startSession(runId);

        LibraryRootsRecord root = firstRootForLibrary(unit.getLibraryId());
        String workId = UUID.randomUUID().toString();
        String mode = "AUDIOBOOK".equalsIgnoreCase(unit.getMediaType()) ? "AUDIOBOOK"
                : ("COMIC".equalsIgnoreCase(unit.getMediaType()) ? "COMIC" : "EBOOK");

        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, workId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, unit.getLibraryId())
                .set(Works.WORKS.LIBRARY_ROOT_ID, root != null ? root.getId() : null)
                .set(Works.WORKS.MEDIA_MODE, mode)
                .set(Works.WORKS.IS_PHYSICAL, 0)
                .set(Works.WORKS.TITLE, title)
                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                .set(Works.WORKS.IS_MISSING, 0)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();
        session.recordCreated("WORK", workId);

        if (author != null && !author.isBlank()) {
            linkContributorWithProvenance(session, workId, author, "AUTHOR", "AUTHOR", 0, now);
        }
        String series = req != null && req.seriesName() != null && !req.seriesName().isBlank() ? req.seriesName() : unit.getSeriesHint();
        if (series != null && !series.isBlank()) {
            Double posNum = req != null ? parseNullableDouble(req.seriesPosition()) : null;
            linkSeriesWithProvenance(session, workId, series, req != null ? req.seriesPosition() : null, posNum, now);
        }

        // Attach MediaFile pointing to unit path
        Path p = Path.of(unit.getPath());
        String fileName = p.getFileName() != null ? p.getFileName().toString() : unit.getPath();
        String ext = FormatSniffer.extractExtension(fileName);
        String detectedType = ext.isBlank() ? "EPUB" : ("kepub.epub".equals(ext) ? "KEPUB" : ext.toUpperCase(Locale.ROOT));
        String canonicalExt = ext.isBlank() ? ".epub" : "." + ext;
        String relPath = unit.getPath();
        if (root != null) {
            Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
            Path abs = p.toAbsolutePath().normalize();
            if (abs.startsWith(rootPath)) {
                relPath = rootPath.relativize(abs).toString().replace('\\', '/');
            }
        }
        String mfId = UUID.randomUUID().toString();
        writeDsl.insertInto(MediaFiles.MEDIA_FILES)
                .set(MediaFiles.MEDIA_FILES.ID, mfId)
                .set(MediaFiles.MEDIA_FILES.WORK_ID, workId)
                .set(MediaFiles.MEDIA_FILES.SLOT, mode)
                .set(MediaFiles.MEDIA_FILES.ROLE, "PRIMARY")
                .set(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED, Files.isDirectory(p) ? 1 : 0)
                .set(MediaFiles.MEDIA_FILES.FILE_TYPE, detectedType)
                .set(MediaFiles.MEDIA_FILES.EXTENSION, canonicalExt)
                .set(MediaFiles.MEDIA_FILES.REL_PATH, relPath)
                .set(MediaFiles.MEDIA_FILES.FILE_NAME, fileName)
                .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, Files.isRegularFile(p) ? safeFileSize(p) : 0L)
                .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                .set(MediaFiles.MEDIA_FILES.ADDED_AT, now)
                .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                .execute();
        session.recordCreated("MEDIA_FILE", mfId);

        // Save snapshot of unmatched_unit before deleting so Undo restores it!
        Map<String, Object> unitSnap = new LinkedHashMap<>();
        unitSnap.put("libraryId", unit.getLibraryId());
        unitSnap.put("path", unit.getPath());
        unitSnap.put("mediaType", unit.getMediaType());
        unitSnap.put("guessedAuthor", unit.getGuessedAuthor());
        unitSnap.put("guessedTitle", unit.getGuessedTitle());
        unitSnap.put("seriesHint", unit.getSeriesHint());
        unitSnap.put("isIgnored", unit.getIsIgnored());
        unitSnap.put("createdAt", unit.getCreatedAt());
        session.recordUpdated("UNMATCHED_UNIT", unitId, unitSnap);

        writeDsl.deleteFrom(UnmatchedUnits.UNMATCHED_UNITS).where(UnmatchedUnits.UNMATCHED_UNITS.ID.eq(unitId)).execute();
        workUpsert.refreshFtsSummaryColumnsOn(writeDsl, workId);
        finishRun(runId, "COMPLETED", Map.of(), Map.of("workId", workId, "unitId", unitId), null);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.MIGRATION_EXECUTED, "INFO", principal, "UNMATCHED_UNIT", unitId, ip, ua, Map.of("runId", runId, "workId", workId));

        return new AdoptUnmatchedResult(runId, unitId, workId, title);
    }

    @Transactional
    public void setUnmatchedIgnored(YolkPrincipal principal, String unitId, boolean ignored) {
        requireMigrationPermission(principal);
        writeDsl.update(UnmatchedUnits.UNMATCHED_UNITS)
                .set(UnmatchedUnits.UNMATCHED_UNITS.IS_IGNORED, ignored ? 1 : 0)
                .set(UnmatchedUnits.UNMATCHED_UNITS.UPDATED_AT, Instant.now().toString())
                .where(UnmatchedUnits.UNMATCHED_UNITS.ID.eq(unitId))
                .execute();
    }

    // =========================================================================
    // Helpers (CSV parser with UTF-8 BOM & Goodreads ="ISBN", SQLite RO, Provenance)
    // =========================================================================

    public static String cleanGoodreadsIsbn(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("=\"") && s.endsWith("\"") && s.length() >= 3) {
            s = s.substring(2, s.length() - 1);
        }
        s = s.replaceAll("[^0-9Xx]", "").toUpperCase(Locale.ROOT);
        return s.length() == 10 || s.length() == 13 ? s : "";
    }

    public static List<Map<String, String>> parseCsvWithHeader(String content) {
        if (content == null || content.isBlank()) return List.of();
        String s = content.startsWith("\uFEFF") ? content.substring(1) : content;
        List<List<String>> rows = parseRfc4180Rows(s);
        if (rows.size() < 2) return List.of();
        List<String> headers = rows.getFirst().stream().map(String::trim).toList();
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> cols = rows.get(i);
            if (cols.stream().allMatch(String::isBlank)) continue;
            Map<String, String> map = new LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) {
                map.put(headers.get(c), c < cols.size() ? cols.get(c) : "");
            }
            out.add(map);
        }
        return out;
    }

    private static List<List<String>> parseRfc4180Rows(String s) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (ch == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (ch == '\r') {
                    // skip CR
                } else if (ch == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    private String findMatchingWorkId(String isbn13, String isbn10, String title, String author) {
        String norm13 = !isbn13.isEmpty() ? isbn13 : DuplicateDetectionService.normalizeIsbnTo13(isbn10);
        if (!norm13.isEmpty()) {
            String byIsbn = writeDsl.select(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID)
                    .from(WorkIdentifiers.WORK_IDENTIFIERS)
                    .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID).and(Works.WORKS.DELETED_AT.isNull()))
                    .where(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("isbn13", "isbn10")
                            .and(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID.in(norm13, isbn10)))
                    .limit(1)
                    .fetchOneInto(String.class);
            if (byIsbn != null) return byIsbn;
        }
        String sortTitle = TextNormalizer.titleSortKey(title);
        if (!sortTitle.isEmpty()) {
            if (author != null && !author.isBlank()) {
                String normAuthor = TextNormalizer.foldForSearch(author);
                String byTa = writeDsl.select(Works.WORKS.ID)
                        .from(Works.WORKS)
                        .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(Works.WORKS.ID))
                        .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                        .where(Works.WORKS.DELETED_AT.isNull()
                                .and(Works.WORKS.SORT_TITLE.eq(sortTitle))
                                .and(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(normAuthor)))
                        .limit(1)
                        .fetchOneInto(String.class);
                if (byTa != null) return byTa;
            }
        }
        return null;
    }

    private void upsertProgressWithProvenance(MigrationProvenanceRecorder.Session session, String userId, String workId,
                                              String status, Double rating, double pct, String dateFinished, String now) {
        UserWorkProgressRecord existing = writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId)))
                .fetchOne();
        if (existing == null) {
            writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, userId)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, dateFinished)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                    .execute();
            session.recordCreated("PROGRESS", userId + "::" + workId);
        } else {
            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("readStatus", existing.getReadStatus());
            snap.put("personalRating", existing.getPersonalRating());
            snap.put("progressPercent", existing.getProgressPercent());
            snap.put("dateFinished", existing.getDateFinished());
            session.recordUpdated("PROGRESS", userId + "::" + workId, snap);

            writeDsl.update(UserWorkProgress.USER_WORK_PROGRESS)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating != null ? rating : existing.getPersonalRating())
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, Math.max(pct, existing.getProgressPercent() == null ? 0.0 : existing.getProgressPercent()))
                    .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, dateFinished != null ? dateFinished : existing.getDateFinished())
                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                    .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                            .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId)))
                    .execute();
        }
    }

    private void upsertMonitoredAuthorWithProvenance(MigrationProvenanceRecorder.Session session, String rawName,
                                                     String bio, String monitorMode, String mediaMode, String now) {
        String name = TextNormalizer.toCanonicalNfc(rawName);
        String norm = TextNormalizer.foldForSearch(name);
        if (norm.isEmpty()) return;
        var existing = writeDsl.selectFrom(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm).and(Contributors.CONTRIBUTORS.KIND.eq("AUTHOR")))
                .fetchOne();
        int monitored = "none".equalsIgnoreCase(monitorMode) ? 0 : 1;
        if (existing == null) {
            String cid = UUID.randomUUID().toString();
            writeDsl.insertInto(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.ID, cid)
                    .set(Contributors.CONTRIBUTORS.NAME, name)
                    .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(name))
                    .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                    .set(Contributors.CONTRIBUTORS.KIND, "AUTHOR")
                    .set(Contributors.CONTRIBUTORS.DESCRIPTION, bio)
                    .set(Contributors.CONTRIBUTORS.MONITORED, monitored)
                    .set(Contributors.CONTRIBUTORS.MONITOR_MODE, monitorMode)
                    .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, mediaMode)
                    .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .execute();
            session.recordCreated("CONTRIBUTOR", cid);
        } else {
            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("monitored", existing.getMonitored());
            snap.put("monitorMode", existing.getMonitorMode());
            snap.put("preferredMediaMode", existing.getPreferredMediaMode());
            session.recordUpdated("CONTRIBUTOR", existing.getId(), snap);
            writeDsl.update(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.MONITORED, monitored)
                    .set(Contributors.CONTRIBUTORS.MONITOR_MODE, monitorMode)
                    .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, mediaMode)
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .where(Contributors.CONTRIBUTORS.ID.eq(existing.getId()))
                    .execute();
        }
    }

    private void linkContributorWithProvenance(MigrationProvenanceRecorder.Session session, String workId,
                                               String rawName, String kind, String role, int order, String now) {
        String name = TextNormalizer.toCanonicalNfc(rawName);
        String norm = TextNormalizer.foldForSearch(name);
        if (norm.isEmpty()) return;
        String cid = writeDsl.select(Contributors.CONTRIBUTORS.ID).from(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm).and(Contributors.CONTRIBUTORS.KIND.eq(kind)))
                .fetchOneInto(String.class);
        if (cid == null) {
            cid = UUID.randomUUID().toString();
            writeDsl.insertInto(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.ID, cid)
                    .set(Contributors.CONTRIBUTORS.NAME, name)
                    .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(name))
                    .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                    .set(Contributors.CONTRIBUTORS.KIND, kind)
                    .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .execute();
            session.recordCreated("CONTRIBUTOR", cid);
        }
        writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, workId)
                .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, cid)
                .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, role)
                .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, order)
                .onConflictDoNothing()
                .execute();
    }

    private void linkSeriesWithProvenance(MigrationProvenanceRecorder.Session session, String workId,
                                          String rawTitle, String posStr, Double posNum, String now) {
        String title = TextNormalizer.toCanonicalNfc(rawTitle);
        String norm = TextNormalizer.foldForSearch(title);
        if (norm.isEmpty()) return;
        String sid = writeDsl.select(Series.SERIES.ID).from(Series.SERIES)
                .where(Series.SERIES.NORMALIZED_TITLE.eq(norm))
                .fetchOneInto(String.class);
        if (sid == null) {
            sid = UUID.randomUUID().toString();
            writeDsl.insertInto(Series.SERIES)
                    .set(Series.SERIES.ID, sid)
                    .set(Series.SERIES.TITLE, title)
                    .set(Series.SERIES.SORT_TITLE, TextNormalizer.titleSortKey(title))
                    .set(Series.SERIES.NORMALIZED_TITLE, norm)
                    .set(Series.SERIES.CREATED_AT, now)
                    .set(Series.SERIES.UPDATED_AT, now)
                    .execute();
            session.recordCreated("SERIES", sid);
        }
        writeDsl.insertInto(WorkSeries.WORK_SERIES)
                .set(WorkSeries.WORK_SERIES.WORK_ID, workId)
                .set(WorkSeries.WORK_SERIES.SERIES_ID, sid)
                .set(WorkSeries.WORK_SERIES.POSITION_STR, posStr)
                .set(WorkSeries.WORK_SERIES.POSITION_NUM, posNum)
                .set(WorkSeries.WORK_SERIES.SOURCE, "MIGRATION")
                .onConflictDoNothing()
                .execute();
    }

    private void linkTaxonomyWithProvenance(MigrationProvenanceRecorder.Session session, String workId,
                                            String kind, String rawName, String now) {
        String name = TextNormalizer.toCanonicalNfc(rawName);
        String norm = TextNormalizer.foldForSearch(name);
        if (norm.isEmpty()) return;
        String tid = writeDsl.select(Taxonomies.TAXONOMIES.ID).from(Taxonomies.TAXONOMIES)
                .where(Taxonomies.TAXONOMIES.KIND.eq(kind).and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.eq(norm)))
                .fetchOneInto(String.class);
        if (tid == null) {
            tid = UUID.randomUUID().toString();
            writeDsl.insertInto(Taxonomies.TAXONOMIES)
                    .set(Taxonomies.TAXONOMIES.ID, tid)
                    .set(Taxonomies.TAXONOMIES.KIND, kind)
                    .set(Taxonomies.TAXONOMIES.NAME, name)
                    .set(Taxonomies.TAXONOMIES.NORMALIZED_NAME, norm)
                    .set(Taxonomies.TAXONOMIES.CREATED_AT, now)
                    .execute();
            session.recordCreated("TAXONOMY", tid);
        }
        writeDsl.insertInto(WorkTaxonomies.WORK_TAXONOMIES)
                .set(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID, workId)
                .set(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID, tid)
                .onConflictDoNothing()
                .execute();
    }

    private String ensureShelfWithProvenance(MigrationProvenanceRecorder.Session session, String userId, String name, String now) {
        String existing = writeDsl.select(Shelves.SHELVES.ID).from(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(userId).and(org.jooq.impl.DSL.lower(Shelves.SHELVES.NAME).eq(name.toLowerCase(Locale.ROOT))))
                .limit(1)
                .fetchOneInto(String.class);
        if (existing != null) return existing;
        String id = UUID.randomUUID().toString();
        writeDsl.insertInto(Shelves.SHELVES)
                .set(Shelves.SHELVES.ID, id)
                .set(Shelves.SHELVES.UUID, UUID.randomUUID().toString())
                .set(Shelves.SHELVES.USER_ID, userId)
                .set(Shelves.SHELVES.NAME, name)
                .set(Shelves.SHELVES.CREATED_AT, now)
                .set(Shelves.SHELVES.UPDATED_AT, now)
                .execute();
        session.recordCreated("SHELF", id);
        return id;
    }

    private void addShelfItemWithProvenance(MigrationProvenanceRecorder.Session session, String shelfId, String workId, String now) {
        boolean exists = writeDsl.fetchExists(ShelfItems.SHELF_ITEMS,
                ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(workId)));
        if (!exists) {
            writeDsl.insertInto(ShelfItems.SHELF_ITEMS)
                    .set(ShelfItems.SHELF_ITEMS.SHELF_ID, shelfId)
                    .set(ShelfItems.SHELF_ITEMS.WORK_ID, workId)
                    .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, 0)
                    .set(ShelfItems.SHELF_ITEMS.ADDED_AT, now)
                    .execute();
            session.recordCreated("SHELF_ITEM", shelfId + "::" + workId);
        }
    }

    private Connection openReadOnlySqlite(Path dbPath) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro&immutable=1");
    }

    private boolean sqliteTableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private List<String> querySingleStrings(Connection conn, String sql, int bookId) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, bookId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String v = rs.getString(1);
                    if (v != null && !v.isBlank()) out.add(v.trim());
                }
            }
        }
        return out;
    }

    private String queryFirstString(Connection conn, String sql, int bookId) throws SQLException {
        List<String> list = querySingleStrings(conn, sql, bookId);
        return list.isEmpty() ? null : list.getFirst();
    }

    private Double queryCalibreRating(Connection conn, int bookId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT r.rating FROM ratings r JOIN books_ratings_link l ON l.rating = r.id WHERE l.book = ? LIMIT 1")) {
            ps.setInt(1, bookId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getDouble(1) / 2.0; // Calibre uses 0..10 scale -> Yolk 0..5
                }
            }
        }
        return null;
    }

    private List<String> readCalibreCustomColumnValues(Connection conn, int colId, int bookId) {
        List<String> vals = new ArrayList<>();
        String table = "custom_column_" + colId;
        String link = "books_custom_column_" + colId + "_link";
        try {
            if (sqliteTableExists(conn, link) && sqliteTableExists(conn, table)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT c.value FROM " + table + " c JOIN " + link + " l ON l.value = c.id WHERE l.book = ?")) {
                    ps.setInt(1, bookId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String v = rs.getString(1);
                            if (v != null && !v.isBlank()) vals.add(v.trim());
                        }
                    }
                }
            } else if (sqliteTableExists(conn, table)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM " + table + " WHERE book = ?")) {
                    ps.setInt(1, bookId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String v = rs.getString(1);
                            if (v != null && !v.isBlank()) vals.add(v.trim());
                        }
                    }
                }
            }
        } catch (SQLException ignored) {
        }
        return vals;
    }

    private JsonNode absGetJson(String url, String token) {
        String raw = restClient.get()
                .uri(URI.create(url))
                .header("Authorization", "Bearer " + token)
                .retrieve()
                .body(String.class);
        return parseJsonNode(raw);
    }

    private String applyPathRemaps(String path, List<PathRemap> remaps) {
        if (path == null || remaps == null) return path == null ? "" : path;
        for (PathRemap rm : remaps) {
            if (rm.remotePrefix() != null && !rm.remotePrefix().isBlank() && path.startsWith(rm.remotePrefix())) {
                return (rm.localPrefix() == null ? "" : rm.localPrefix()) + path.substring(rm.remotePrefix().length());
            }
        }
        return path;
    }

    private String mapCalibreDatatype(String dt, boolean multiple) {
        if (multiple) return "MULTI_TEXT";
        return switch (dt == null ? "text" : dt.toLowerCase(Locale.ROOT)) {
            case "int" -> "INT";
            case "float" -> "FLOAT";
            case "bool" -> "BOOL";
            case "rating" -> "RATING";
            case "enumeration" -> "ENUM";
            case "datetime" -> "DATE";
            default -> "TEXT";
        };
    }

    private String mapReadarrClientType(String impl) {
        String low = impl.toLowerCase(Locale.ROOT);
        if (low.contains("sabnzbd")) return "SABNZBD";
        if (low.contains("nzbget")) return "NZBGET";
        if (low.contains("transmission")) return "TRANSMISSION";
        if (low.contains("deluge")) return "DELUGE";
        if (low.contains("rtorrent")) return "RTORRENT";
        return "QBITTORRENT";
    }

    private String resolveLibraryId(String requested) {
        if (requested != null && !requested.isBlank()) {
            if (writeDsl.fetchExists(Libraries.LIBRARIES, Libraries.LIBRARIES.ID.eq(requested))) {
                return requested;
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target library not found: " + requested);
        }
        String first = writeDsl.select(Libraries.LIBRARIES.ID).from(Libraries.LIBRARIES).limit(1).fetchOneInto(String.class);
        if (first == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No library exists — create a library before migrating");
        }
        return first;
    }

    private LibraryRootsRecord firstRootForLibrary(String libraryId) {
        return writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(libraryId))
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc())
                .limit(1)
                .fetchOne();
    }

    private String createRunRow(String sourceType, String status, String libId, String label, Map<String, Object> opts, String userId) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(MigrationRuns.MIGRATION_RUNS)
                .set(MigrationRuns.MIGRATION_RUNS.ID, id)
                .set(MigrationRuns.MIGRATION_RUNS.SOURCE_TYPE, sourceType)
                .set(MigrationRuns.MIGRATION_RUNS.STATUS, status)
                .set(MigrationRuns.MIGRATION_RUNS.TARGET_LIBRARY_ID, libId)
                .set(MigrationRuns.MIGRATION_RUNS.SOURCE_LABEL, label)
                .set(MigrationRuns.MIGRATION_RUNS.OPTIONS_JSON, writeJson(opts))
                .set(MigrationRuns.MIGRATION_RUNS.PREVIEW_JSON, "{}")
                .set(MigrationRuns.MIGRATION_RUNS.STATS_JSON, "{}")
                .set(MigrationRuns.MIGRATION_RUNS.TRIGGERED_BY_USER_ID, userId)
                .set(MigrationRuns.MIGRATION_RUNS.STARTED_AT, now)
                .set(MigrationRuns.MIGRATION_RUNS.CREATED_AT, now)
                .set(MigrationRuns.MIGRATION_RUNS.UPDATED_AT, now)
                .execute();
        return id;
    }

    private void finishRun(String runId, String status, Map<String, Object> preview, Map<String, Object> stats, String error) {
        String now = Instant.now().toString();
        writeDsl.update(MigrationRuns.MIGRATION_RUNS)
                .set(MigrationRuns.MIGRATION_RUNS.STATUS, status)
                .set(MigrationRuns.MIGRATION_RUNS.PREVIEW_JSON, writeJson(preview))
                .set(MigrationRuns.MIGRATION_RUNS.STATS_JSON, writeJson(stats))
                .set(MigrationRuns.MIGRATION_RUNS.ERROR_MESSAGE, error)
                .set(MigrationRuns.MIGRATION_RUNS.FINISHED_AT, now)
                .set(MigrationRuns.MIGRATION_RUNS.UPDATED_AT, now)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .execute();
    }

    private MigrationRunView loadRunOnWrite(String runId) {
        MigrationRunsRecord rec = writeDsl.selectFrom(MigrationRuns.MIGRATION_RUNS)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .fetchOne();
        return toView(rec);
    }

    private MigrationRunView toView(MigrationRunsRecord r) {
        return new MigrationRunView(
                r.getId(), r.getSourceType(), r.getStatus(), r.getTargetLibraryId(), r.getSourceLabel(),
                parseMap(r.getPreviewJson()), parseMap(r.getStatsJson()),
                r.getErrorMessage(), r.getStartedAt(), r.getFinishedAt(), r.getRolledBackAt(), r.getCreatedAt()
        );
    }

    private String sanitizeSlug(String raw) {
        String s = raw == null ? "custom" : raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "custom" : s;
    }

    private String normalizeLang2(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "fra", "fre", "french" -> "fr";
            case "eng", "english" -> "en";
            case "deu", "ger", "german" -> "de";
            case "spa", "spanish" -> "es";
            default -> s.length() > 5 ? s.substring(0, 2) : s;
        };
    }

    private Integer extractYear(String raw) {
        if (raw == null) return null;
        var m = java.util.regex.Pattern.compile("(1\\d{3}|20\\d{2})").matcher(raw);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private Double parseNullableDouble(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Double.parseDouble(raw.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int parseIntOrZero(String raw) {
        Integer v = parseIntOrNull(raw);
        return v == null ? 0 : v;
    }

    private Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Set<String> normalizeLowerSet(List<String> list) {
        if (list == null) return Set.of();
        Set<String> out = new HashSet<>();
        for (String s : list) {
            if (s != null && !s.isBlank()) out.add(s.trim().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private long safeFileSize(Path p) {
        try {
            return Files.size(p);
        } catch (Exception e) {
            return 0L;
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private JsonNode parseJsonNode(String json) {
        if (json == null || json.isBlank()) return objectMapper.createObjectNode();
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private void requireMigrationPermission(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_MANAGE_LIBRARY) && !principal.isAdmin())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_MANAGE_LIBRARY permission");
        }
    }
}
