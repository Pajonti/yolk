package eu.pajonti.yolk.migrations;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.Blocklist;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.DownloadClients;
import eu.pajonti.yolk.jooq.tables.Indexers;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.Shelves;
import eu.pajonti.yolk.jooq.tables.UnmatchedUnits;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationSuiteRollbackIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-migrations-test-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> TEMP_ROOT.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> TEMP_ROOT.resolve("libraries").toString());
        r.add("yolk.ingest-dir", () -> TEMP_ROOT.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> TEMP_ROOT.resolve("downloads").toString());
    }

    @Autowired UserService userService;
    @Autowired LibraryService libraryService;
    @Autowired MigrationEngineService migrationService;
    @Autowired MigrationProvenanceRecorder provenanceRecorder;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    YolkPrincipal admin;
    LibraryService.LibraryView library;
    Path libRoot;

    @BeforeAll
    void setup() throws Exception {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        var rec = userService.findRecordByUsername("admin").orElseThrow();
        admin = userService.toPrincipal(rec, "sess-mig", YolkPrincipal.AuthSource.COOKIE);

        libRoot = TEMP_ROOT.resolve("libraries/main");
        Files.createDirectories(libRoot);
        library = libraryService.create(new LibraryService.CreateLibraryInput(
                "Main Library", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                "book", "BOOK", false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(libRoot.toString(), "ANY", true)),
                null
        ));
    }

    @Test
    void importsCalibreDbWithCustomColumnsAndRollsBackCleanly() throws Exception {
        Path calibreDir = TEMP_ROOT.resolve("calibre_src");
        Files.createDirectories(calibreDir);
        Path calibreDb = calibreDir.resolve("metadata.db");
        createSampleCalibreDb(calibreDb);

        var dryRun = migrationService.importCalibre(admin, new MigrationEngineService.CalibreImportRequest(
                calibreDb.toString(), calibreDir.toString(), library.id(), false, false, true, true
        ), "127.0.0.1", "JUnit");
        assertThat(dryRun.status()).isEqualTo("PREVIEW");
        assertThat(((Number) dryRun.stats().get("booksFound")).intValue()).isEqualTo(1);
        assertThat(readDsl.selectCount().from(Works.WORKS).fetchOne(0, Integer.class)).isZero();

        var run = migrationService.importCalibre(admin, new MigrationEngineService.CalibreImportRequest(
                calibreDb.toString(), calibreDir.toString(), library.id(), false, false, true, false
        ), "127.0.0.1", "JUnit");
        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(((Number) run.stats().get("booksCreated")).intValue()).isEqualTo(1);
        assertThat(((Number) run.stats().get("customFieldsCreated")).intValue()).isEqualTo(1);
        assertThat(((Number) run.stats().get("customValuesCreated")).intValue()).isEqualTo(1);

        assertThat(readDsl.fetchExists(CustomFieldDefs.CUSTOM_FIELD_DEFS, CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq("calibre_reading_mood"))).isTrue();
        assertThat(readDsl.selectCount().from(WorkCustomValues.WORK_CUSTOM_VALUES).fetchOne(0, Integer.class)).isEqualTo(1);

        // Preview and execute FULL rollback
        var rbPreview = provenanceRecorder.previewRollback(run.id());
        assertThat(rbPreview.toDeleteCount()).isGreaterThanOrEqualTo(4);
        var rb = provenanceRecorder.executeRollback(admin, run.id(), "127.0.0.1", "JUnit");
        assertThat(rb.status()).isEqualTo("ROLLED_BACK");
        assertThat(rb.deletedCount()).isGreaterThanOrEqualTo(4);
        assertThat(readDsl.selectCount().from(Works.WORKS).fetchOne(0, Integer.class)).isZero();
        assertThat(readDsl.fetchExists(CustomFieldDefs.CUSTOM_FIELD_DEFS, CustomFieldDefs.CUSTOM_FIELD_DEFS.SLUG.eq("calibre_reading_mood"))).isFalse();
    }

    @Test
    void importsReadarrDbGoodreadsCsvGrimmoryJsonAndUnmatchedAdoptionWithFullRollback() throws Exception {
        // 1. Readarr DB import + rollback
        Path readarrDb = TEMP_ROOT.resolve("readarr.db");
        createSampleReadarrDb(readarrDb);
        var readarrRun = migrationService.importReadarr(admin, new MigrationEngineService.ReadarrImportRequest(
                readarrDb.toString(), true, true, true, true, false
        ), "127.0.0.1", "JUnit");
        assertThat(((Number) readarrRun.stats().get("authorsImported")).intValue()).isEqualTo(1);
        assertThat(((Number) readarrRun.stats().get("indexersImported")).intValue()).isEqualTo(1);
        assertThat(((Number) readarrRun.stats().get("downloadClientsImported")).intValue()).isEqualTo(1);
        assertThat(((Number) readarrRun.stats().get("blocklistImported")).intValue()).isEqualTo(1);
        assertThat(readDsl.selectCount().from(Indexers.INDEXERS).fetchOne(0, Integer.class)).isEqualTo(1);
        assertThat(readDsl.selectCount().from(DownloadClients.DOWNLOAD_CLIENTS).fetchOne(0, Integer.class)).isEqualTo(1);
        assertThat(readDsl.selectCount().from(Blocklist.BLOCKLIST).fetchOne(0, Integer.class)).isEqualTo(1);

        provenanceRecorder.executeRollback(admin, readarrRun.id(), "127.0.0.1", "JUnit");
        assertThat(readDsl.selectCount().from(Indexers.INDEXERS).fetchOne(0, Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(DownloadClients.DOWNLOAD_CLIENTS).fetchOne(0, Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(Blocklist.BLOCKLIST).fetchOne(0, Integer.class)).isZero();

        // 2. Goodreads CSV 2-phase (with UTF-8 BOM + ="ISBN13" escaping) + rollback
        String grCsv = "\uFEFFBook Id,Title,Author,ISBN,ISBN13,My Rating,Publisher,Number of Pages,Original Publication Year,Date Read,Bookshelves,Exclusive Shelf,My Review\n"
                + "1,\"Foundation\",Isaac Asimov,\"=\"\"0553293354\"\"\",\"=\"\"9780553293357\"\"\",5,Bantam,255,1951,2026/02/15,\"sci-fi-classics, favorites\",read,\"Masterpiece of psychohistory\"\n"
                + "2,\"Ignored Book\",Someone,\"=\"\"\"\"\",\"=\"\"\"\"\",0,Pub,100,2000,,\"to-read\",to-read,\"\"\n";
        var grPreview = migrationService.previewGoodreadsCsv(admin, new MigrationEngineService.GoodreadsPreviewRequest(
                library.id(), grCsv, List.of("read"), List.of(), true
        ));
        assertThat(grPreview.status()).isEqualTo("PREVIEW");
        assertThat(((Number) grPreview.preview().get("eligibleRows")).intValue()).isEqualTo(1);
        assertThat(((Number) grPreview.preview().get("filteredOut")).intValue()).isEqualTo(1);

        var grCommit = migrationService.commitGoodreadsRun(admin, grPreview.id(),
                new MigrationEngineService.GoodreadsCommitRequest(true, true, true), "127.0.0.1", "JUnit");
        assertThat(grCommit.status()).isEqualTo("COMPLETED");
        assertThat(((Number) grCommit.stats().get("worksCreated")).intValue()).isEqualTo(1);
        assertThat(((Number) grCommit.stats().get("reviewsImported")).intValue()).isEqualTo(1);
        assertThat(readDsl.selectCount().from(UserWorkProgress.USER_WORK_PROGRESS).fetchOne(0, Integer.class)).isEqualTo(1);
        assertThat(readDsl.selectCount().from(NotebookEntries.NOTEBOOK_ENTRIES).fetchOne(0, Integer.class)).isEqualTo(1);
        assertThat(readDsl.selectCount().from(Shelves.SHELVES).fetchOne(0, Integer.class)).isGreaterThanOrEqualTo(2);

        provenanceRecorder.executeRollback(admin, grCommit.id(), "127.0.0.1", "JUnit");
        assertThat(readDsl.selectCount().from(Works.WORKS).fetchOne(0, Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(NotebookEntries.NOTEBOOK_ENTRIES).fetchOne(0, Integer.class)).isZero();

        // 3. Grimmory JSON import + rollback
        String grimmoryJson = """
                {
                  "shelves": [{"name": "Grimmory Favorites"}],
                  "books": [{
                    "title": "Hyperion",
                    "authors": ["Dan Simmons"],
                    "series": "Hyperion Cantos",
                    "seriesNumber": 1,
                    "tags": ["Space Opera"],
                    "shelves": ["Grimmory Favorites"],
                    "readStatus": "READ",
                    "rating": 5,
                    "notes": ["The Shrike awaits."]
                  }]
                }
                """;
        var grimRun = migrationService.importGrimmoryJson(admin, new MigrationEngineService.GrimmoryImportRequest(
                library.id(), grimmoryJson, false
        ), "127.0.0.1", "JUnit");
        assertThat(((Number) grimRun.stats().get("worksCreated")).intValue()).isEqualTo(1);
        assertThat(((Number) grimRun.stats().get("notesCreated")).intValue()).isEqualTo(1);
        provenanceRecorder.executeRollback(admin, grimRun.id(), "127.0.0.1", "JUnit");
        assertThat(readDsl.selectCount().from(Works.WORKS).fetchOne(0, Integer.class)).isZero();

        // 4. Unmatched Unit Adoption + Undo (Rollback restores unmatched_unit and deletes adopted work!)
        String unitId = UUID.randomUUID().toString();
        Path orphan = libRoot.resolve("orphan_novel.epub");
        Files.writeString(orphan, "dummy");
        String now = Instant.now().toString();
        writeDsl.insertInto(UnmatchedUnits.UNMATCHED_UNITS)
                .set(UnmatchedUnits.UNMATCHED_UNITS.ID, unitId)
                .set(UnmatchedUnits.UNMATCHED_UNITS.LIBRARY_ID, library.id())
                .set(UnmatchedUnits.UNMATCHED_UNITS.PATH, orphan.toString())
                .set(UnmatchedUnits.UNMATCHED_UNITS.MEDIA_TYPE, "BOOK")
                .set(UnmatchedUnits.UNMATCHED_UNITS.GUESSED_TITLE, "Orphan Novel")
                .set(UnmatchedUnits.UNMATCHED_UNITS.GUESSED_AUTHOR, "Jane Doe")
                .set(UnmatchedUnits.UNMATCHED_UNITS.IS_IGNORED, 0)
                .set(UnmatchedUnits.UNMATCHED_UNITS.CREATED_AT, now)
                .set(UnmatchedUnits.UNMATCHED_UNITS.UPDATED_AT, now)
                .execute();

        var adopted = migrationService.adoptUnmatchedUnit(admin, unitId,
                new MigrationEngineService.AdoptUnmatchedRequest("Adopted Novel", "Jane Doe", "Mystery", "1"),
                "127.0.0.1", "JUnit");
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.ID.eq(adopted.workId()))).isTrue();
        assertThat(readDsl.fetchExists(UnmatchedUnits.UNMATCHED_UNITS, UnmatchedUnits.UNMATCHED_UNITS.ID.eq(unitId))).isFalse();

        // Undo via rollback!
        var undo = provenanceRecorder.executeRollback(admin, adopted.runId(), "127.0.0.1", "JUnit");
        assertThat(undo.restoredCount()).isEqualTo(1);
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.ID.eq(adopted.workId()))).isFalse();
        assertThat(readDsl.fetchExists(UnmatchedUnits.UNMATCHED_UNITS, UnmatchedUnits.UNMATCHED_UNITS.ID.eq(unitId))).isTrue();
        assertThat(readDsl.selectCount().from(Contributors.CONTRIBUTORS).fetchOne(0, Integer.class)).isZero();
    }

    private void createSampleCalibreDb(Path dbFile) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE books (id INTEGER PRIMARY KEY, title TEXT, sort TEXT, pubdate TEXT, path TEXT, isbn TEXT, series_index REAL, has_cover INTEGER)");
            st.execute("CREATE TABLE authors (id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE books_authors_link (id INTEGER PRIMARY KEY, book INTEGER, author INTEGER)");
            st.execute("CREATE TABLE series (id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE books_series_link (id INTEGER PRIMARY KEY, book INTEGER, series INTEGER)");
            st.execute("CREATE TABLE tags (id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE books_tags_link (id INTEGER PRIMARY KEY, book INTEGER, tag INTEGER)");
            st.execute("CREATE TABLE publishers (id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE books_publishers_link (id INTEGER PRIMARY KEY, book INTEGER, publisher INTEGER)");
            st.execute("CREATE TABLE languages (id INTEGER PRIMARY KEY, lang_code TEXT)");
            st.execute("CREATE TABLE books_languages_link (id INTEGER PRIMARY KEY, book INTEGER, lang_code INTEGER)");
            st.execute("CREATE TABLE comments (id INTEGER PRIMARY KEY, book INTEGER, text TEXT)");
            st.execute("CREATE TABLE ratings (id INTEGER PRIMARY KEY, rating INTEGER)");
            st.execute("CREATE TABLE books_ratings_link (id INTEGER PRIMARY KEY, book INTEGER, rating INTEGER)");
            st.execute("CREATE TABLE custom_columns (id INTEGER PRIMARY KEY, label TEXT, name TEXT, datatype TEXT, is_multiple INTEGER)");
            st.execute("CREATE TABLE custom_column_1 (id INTEGER PRIMARY KEY, value TEXT)");
            st.execute("CREATE TABLE books_custom_column_1_link (id INTEGER PRIMARY KEY, book INTEGER, value INTEGER)");

            st.execute("INSERT INTO books VALUES (1, 'Le Comte de Monte-Cristo', 'Comte de Monte-Cristo', '1844-01-01', 'Alexandre Dumas/Monte-Cristo (1)', '9782070405732', 1.0, 0)");
            st.execute("INSERT INTO authors VALUES (1, 'Alexandre Dumas')");
            st.execute("INSERT INTO books_authors_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO series VALUES (1, 'Classiques Français')");
            st.execute("INSERT INTO books_series_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO tags VALUES (1, 'Aventure')");
            st.execute("INSERT INTO books_tags_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO publishers VALUES (1, 'Gallimard')");
            st.execute("INSERT INTO books_publishers_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO languages VALUES (1, 'fra')");
            st.execute("INSERT INTO books_languages_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO comments VALUES (1, 1, 'Chef-d''oeuvre de vengeance.')");
            st.execute("INSERT INTO ratings VALUES (1, 10)");
            st.execute("INSERT INTO books_ratings_link VALUES (1, 1, 1)");
            st.execute("INSERT INTO custom_columns VALUES (1, 'reading_mood', 'Reading Mood', 'text', 0)");
            st.execute("INSERT INTO custom_column_1 VALUES (1, 'Epic Revenge')");
            st.execute("INSERT INTO books_custom_column_1_link VALUES (1, 1, 1)");
        }
    }

    private void createSampleReadarrDb(Path dbFile) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE AuthorMetadata (Id INTEGER PRIMARY KEY, Name TEXT, Overview TEXT)");
            st.execute("CREATE TABLE Authors (Id INTEGER PRIMARY KEY, AuthorMetadataId INTEGER, Monitored INTEGER)");
            st.execute("CREATE TABLE Indexers (Id INTEGER PRIMARY KEY, Name TEXT, Implementation TEXT, Settings TEXT, Priority INTEGER, EnableRss INTEGER, EnableAutomaticSearch INTEGER, EnableInteractiveSearch INTEGER)");
            st.execute("CREATE TABLE DownloadClients (Id INTEGER PRIMARY KEY, Name TEXT, Implementation TEXT, Settings TEXT, Priority INTEGER, Enable INTEGER)");
            st.execute("CREATE TABLE Blocklist (Id INTEGER PRIMARY KEY, SourceTitle TEXT, Message TEXT)");

            st.execute("INSERT INTO AuthorMetadata VALUES (1, 'Ursula K. Le Guin', 'Sci-fi legend')");
            st.execute("INSERT INTO Authors VALUES (1, 1, 1)");
            st.execute("INSERT INTO Indexers VALUES (1, 'My Torznab', 'Torznab', '{\"baseUrl\":\"http://prowlarr:9696/1/api\",\"apiKey\":\"secret-key\"}', 20, 1, 1, 1)");
            st.execute("INSERT INTO DownloadClients VALUES (1, 'qBit Local', 'QBittorrent', '{\"host\":\"qbittorrent\",\"port\":8080,\"useSsl\":false,\"username\":\"admin\",\"password\":\"pass\"}', 10, 1)");
            st.execute("INSERT INTO Blocklist VALUES (1, 'Bad.Release.2025.EPUB', 'Corrupted archive')");
        }
    }
}
