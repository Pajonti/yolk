package eu.pajonti.yolk.acquisition.pipeline;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.acquisition.clients.DownloadClientAdapter;
import eu.pajonti.yolk.acquisition.clients.DownloadClientService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class DownloadPipelineAndFsmIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase2-pipeline-");
            Files.createDirectories(TEMP_ROOT.resolve("downloads"));
            Files.createDirectories(TEMP_ROOT.resolve("libraries/books"));
            Files.createDirectories(TEMP_ROOT.resolve("external-drop"));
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
        r.add("yolk.cache-dir", () -> TEMP_ROOT.resolve("cache").toString());
        r.add("yolk.allow-loopback-services", () -> "true");
    }

    @Autowired DownloadImportService importService;
    @Autowired DownloadMonitorService monitorService;
    @Autowired DownloadStateMachine stateMachine;
    @Autowired DownloadClientService clientService;
    @Autowired LibraryService libraryService;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void safeZipBlocksZipSlipAndZipBombsWithRollback() throws Exception {
        // 1. Zip-Slip archive
        Path slipZip = TEMP_ROOT.resolve("slip.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(slipZip))) {
            zos.putNextEntry(new ZipEntry("good.txt"));
            zos.write("ok".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("../evil-escape.epub"));
            zos.write("escape".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        Path dest1 = TEMP_ROOT.resolve("extract-slip");
        assertThatThrownBy(() -> SafeZipExtractor.extractAllSafely(List.of(slipZip), dest1))
                .isInstanceOf(SafeZipExtractor.ZipSecurityException.class)
                .hasMessageContaining("Zip-Slip");
        // Verify rollback deleted good.txt too
        assertThat(dest1.resolve("good.txt")).doesNotExist();

        // 2. Zip-Bomb (> 100x compression ratio: 3 MiB of zeros compresses to ~3 KiB => ~1000x)
        Path bombZip = TEMP_ROOT.resolve("bomb.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(bombZip))) {
            zos.putNextEntry(new ZipEntry("zeros.epub"));
            byte[] zeros = new byte[64 * 1024];
            for (int i = 0; i < 48; i++) zos.write(zeros); // 3 MiB
            zos.closeEntry();
        }
        Path dest2 = TEMP_ROOT.resolve("extract-bomb");
        assertThatThrownBy(() -> SafeZipExtractor.extractAllSafely(List.of(bombZip), dest2))
                .isInstanceOf(SafeZipExtractor.ZipSecurityException.class)
                .hasMessageContaining("Zip-Bomb");
        assertThat(dest2.resolve("zeros.epub")).doesNotExist();
    }

    @Test
    void endToEndGrabPollHardlinkImportRejectLanguageContentCheckPairGatingAndStallGuard() throws Exception {
        Path libDir = TEMP_ROOT.resolve("libraries/books");
        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Books", "BOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                null, null, null, List.of(new LibraryService.CreateRootInput(libDir.toString(), "ANY", true)), null
        ));
        String workId = createWork(lib.id(), "Dune", "Frank Herbert", "fr");

        // Create a real valid EPUB inside /downloads/dune-torrent/
        Path dlFolder = TEMP_ROOT.resolve("downloads/dune-torrent");
        Files.createDirectories(dlFolder);
        Path epubSeed = dlFolder.resolve("Dune.epub");
        writeMinimalEpub(epubSeed, "Dune", "Frank Herbert", "en"); // allowed lang 'en' vs work 'fr' => LANGUAGE_CORRECTED!
        Files.writeString(dlFolder.resolve("release.nfo"), "ignored artifact");
        Files.writeString(dlFolder.resolve("check.par2"), "ignored par2");

        // Mock qBittorrent returning the completed torrent
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String hash = "1111222233334444555566667777888899990000";
        http.createContext("/api/v2/auth/login", ex -> {
            ex.getResponseHeaders().add("Set-Cookie", "SID=ok; Path=/");
            byte[] b = "Ok.".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/api/v2/torrents/add", ex -> {
            byte[] b = "Ok.".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/api/v2/torrents/info", ex -> {
            String json = """
                    [{"hash":"%s","name":"Dune","category":"yolk-ebooks","state":"uploading","progress":1.0,"size":4096,"content_path":"%s"}]
                    """.formatted(hash, dlFolder.toAbsolutePath().toString());
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.start();

        try {
            var qbit = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "qBit-E2E", "QBITTORRENT", "127.0.0.1", http.getAddress().getPort(), false, "",
                    "admin", "pass", null, "yolk-ebooks", null, null, true, true, true, false, 10, List.of(), true
            ));

            // 1. Grab + Poll -> COMPLETED -> IMPORTING -> IMPORTED with hardlink inode preserved + LANGUAGE_CORRECTED
            var grab = importService.grabRelease(new DownloadImportService.GrabInput(
                    workId, "EBOOK", null, qbit.id(), "TORRENT", "Frank Herbert - Dune EPUB",
                    "guid-dune-1", "http://127.0.0.1/dune.torrent", hash, 4096, "EPUB", 95.0,
                    false, true, false, false, null, null
            ));
            assertThat(grab.state()).isEqualTo("GRABBED");

            // Illegal FSM transition test (GRABBED -> IMPORTED directly is forbidden)
            assertThatThrownBy(() -> stateMachine.transition(grab.downloadId(), DownloadState.IMPORTED, null, null, Map.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Illegal download FSM transition");

            int polled = monitorService.pollActiveDownloads();
            assertThat(polled).isEqualTo(1);

            var importedDl = importService.listDownloads(null, 20).stream()
                    .filter(d -> d.id().equals(grab.downloadId())).findFirst().orElseThrow();
            assertThat(importedDl.state()).isEqualTo("IMPORTED");
            assertThat(importedDl.importedFileId()).isNotNull();

            // Verify hardlink preserved exact same unix:ino between /downloads seed and library file!
            String relPath = writeDsl.select(MediaFiles.MEDIA_FILES.REL_PATH)
                    .from(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(importedDl.importedFileId()))
                    .fetchOneInto(String.class);
            Path placedFile = libDir.resolve(relPath);
            assertThat(placedFile).exists();
            assertThat(Files.getAttribute(placedFile, "unix:ino")).isEqualTo(Files.getAttribute(epubSeed, "unix:ino"));

            // Verify LANGUAGE_CORRECTED history & works.language updated from fr -> en
            assertThat(importService.listHistory(workId, 20)).anyMatch(h -> h.eventType().equals("LANGUAGE_CORRECTED"));
            String updatedLang = writeDsl.select(Works.WORKS.LANGUAGE).from(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOneInto(String.class);
            assertThat(updatedLang).isEqualTo("en");

            // 2. 1-Click Reject Import removes library file, keeps /downloads seed, blocklists release, restores WANTED
            importService.rejectImport(grab.downloadId(), "Wrong edition");
            assertThat(placedFile).doesNotExist();
            assertThat(epubSeed).exists(); // Torrent seed untouched!
            assertThat(importService.listBlocklist(20)).anyMatch(b -> "guid-dune-1".equals(b.releaseGuid()));
            String statusAfterReject = writeDsl.select(Works.WORKS.ACQUISITION_STATUS).from(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOneInto(String.class);
            assertThat(statusAfterReject).isEqualTo("WANTED");

            // 3. Disallowed Language (de) -> IMPORT_BLOCKED + BOOK-scoped blocklist
            Path deEpub = TEMP_ROOT.resolve("downloads/dune-de.epub");
            writeMinimalEpub(deEpub, "Dune", "Frank Herbert", "de");
            String deDlId = insertCompletedDownload(workId, "EBOOK", deEpub.toString(), "guid-de", false, false);
            var deRes = importService.importDownload(deDlId, false);
            assertThat(deRes.getState()).isEqualTo("IMPORT_BLOCKED");
            assertThat(importService.listBlocklist(20)).anyMatch(b -> "guid-de".equals(b.releaseGuid()) && "BOOK".equals(b.scope()));

            // 4. Content Check forced BLOCK on slskd when embedded book title contradicts expected work
            Path wrongBook = TEMP_ROOT.resolve("downloads/wrong-slskd.epub");
            writeMinimalEpub(wrongBook, "Cooking With Potatoes", "Chef Bob", "en");
            String slskdDlId = insertCompletedDownload(workId, "EBOOK", wrongBook.toString(), "guid-slskd-wrong", false, true);
            var slskdRes = importService.importDownload(slskdDlId, false);
            assertThat(slskdRes.getState()).isEqualTo("IMPORT_BLOCKED");
            assertThat(slskdRes.getErrorMessage()).contains("slskd forced BLOCK");

            // 5. Pair Gating (placement_mode=external, pair_gating_enabled=true) -> IMPORT_HELD -> force release -> IMPORT_EXTERNAL
            settingsRegistry.updateBatch(Map.of(
                    "acquisition.placement_mode", "external",
                    "acquisition.external_drop_dir", TEMP_ROOT.resolve("external-drop").toString(),
                    "acquisition.pair_gating_enabled", "true"
            ), "test");
            String pairWorkId = createWork(lib.id(), "Foundation", "Isaac Asimov", "en");
            Path foundEpub = TEMP_ROOT.resolve("downloads/foundation.epub");
            writeMinimalEpub(foundEpub, "Foundation", "Isaac Asimov", "en");
            String heldDlId = insertCompletedDownload(pairWorkId, "EBOOK", foundEpub.toString(), "guid-pair-1", false, false);
            var heldRes = importService.importDownload(heldDlId, false);
            assertThat(heldRes.getState()).isEqualTo("IMPORT_HELD");
            assertThat(heldRes.getHeldUntil()).isNotNull();

            var releasedRes = importService.importDownload(heldDlId, true);
            assertThat(releasedRes.getState()).isEqualTo("IMPORT_EXTERNAL");
            assertThat(TEMP_ROOT.resolve("external-drop/Foundation/foundation.epub")).exists();
            settingsRegistry.updateBatch(Map.of("acquisition.placement_mode", "auto", "acquisition.pair_gating_enabled", "false"), "test");

            // 6. >50% Global Outage Stall Guard: 2/2 stalled simultaneously => guard triggers (0 failed)
            String oldStall = Instant.now().minus(5, ChronoUnit.HOURS).toString();
            String s1 = insertDownloadingWithStall(workId, "guid-s1", oldStall);
            String s2 = insertDownloadingWithStall(workId, "guid-s2", oldStall);
            var stallGuarded = monitorService.evaluateStalledDownloads();
            assertThat(stallGuarded.globalOutageGuardTriggered()).isTrue();
            assertThat(stallGuarded.failedCount()).isZero();

            // Add 2 healthy non-stalled downloads (now 2/4 = 50%, not > 50%) => stalls are failed & blocklisted!
            insertDownloadingWithStall(workId, "guid-ok1", null);
            insertDownloadingWithStall(workId, "guid-ok2", null);
            var stallFailed = monitorService.evaluateStalledDownloads();
            assertThat(stallFailed.globalOutageGuardTriggered()).isFalse();
            assertThat(stallFailed.failedCount()).isEqualTo(2);
            assertThat(writeDsl.select(Downloads.DOWNLOADS.STATE).from(Downloads.DOWNLOADS).where(Downloads.DOWNLOADS.ID.eq(s1)).fetchOneInto(String.class))
                    .isEqualTo("FAILED");
        } finally {
            http.stop(0);
        }
    }

    private String createWork(String libraryId, String title, String author, String lang) {
        String workId = UUID.randomUUID().toString();
        String authorId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, workId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, libraryId)
                .set(Works.WORKS.MEDIA_MODE, "EBOOK")
                .set(Works.WORKS.TITLE, title)
                .set(Works.WORKS.SORT_TITLE, title.toLowerCase())
                .set(Works.WORKS.LANGUAGE, lang)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();
        writeDsl.insertInto(Contributors.CONTRIBUTORS)
                .set(Contributors.CONTRIBUTORS.ID, authorId)
                .set(Contributors.CONTRIBUTORS.NAME, author)
                .set(Contributors.CONTRIBUTORS.SORT_NAME, author)
                .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, author.toLowerCase() + "-" + authorId.substring(0, 6))
                .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                .execute();
        writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, workId)
                .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, authorId)
                .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, "AUTHOR")
                .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, 0)
                .execute();
        return workId;
    }

    private String insertCompletedDownload(String workId, String slot, String path, String guid, boolean upgrade, boolean slskd) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Downloads.DOWNLOADS)
                .set(Downloads.DOWNLOADS.ID, id)
                .set(Downloads.DOWNLOADS.WORK_ID, workId)
                .set(Downloads.DOWNLOADS.MEDIA_SLOT, slot)
                .set(Downloads.DOWNLOADS.PROTOCOL, slskd ? "SOULSEEK" : "TORRENT")
                .set(Downloads.DOWNLOADS.RELEASE_TITLE, guid)
                .set(Downloads.DOWNLOADS.RELEASE_GUID, guid)
                .set(Downloads.DOWNLOADS.STATE, DownloadState.COMPLETED.name())
                .set(Downloads.DOWNLOADS.PROGRESS_PERCENT, 100.0)
                .set(Downloads.DOWNLOADS.DOWNLOAD_PATH, path)
                .set(Downloads.DOWNLOADS.IS_UPGRADE, upgrade ? 1 : 0)
                .set(Downloads.DOWNLOADS.IS_SLSKD, slskd ? 1 : 0)
                .set(Downloads.DOWNLOADS.GRABBED_AT, now)
                .set(Downloads.DOWNLOADS.COMPLETED_AT, now)
                .set(Downloads.DOWNLOADS.UPDATED_AT, now)
                .execute();
        return id;
    }

    private String insertDownloadingWithStall(String workId, String guid, String stalledSince) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Downloads.DOWNLOADS)
                .set(Downloads.DOWNLOADS.ID, id)
                .set(Downloads.DOWNLOADS.WORK_ID, workId)
                .set(Downloads.DOWNLOADS.MEDIA_SLOT, "EBOOK")
                .set(Downloads.DOWNLOADS.PROTOCOL, "TORRENT")
                .set(Downloads.DOWNLOADS.RELEASE_TITLE, guid)
                .set(Downloads.DOWNLOADS.RELEASE_GUID, guid)
                .set(Downloads.DOWNLOADS.STATE, DownloadState.DOWNLOADING.name())
                .set(Downloads.DOWNLOADS.PROGRESS_PERCENT, 10.0)
                .set(Downloads.DOWNLOADS.STALLED_SINCE, stalledSince)
                .set(Downloads.DOWNLOADS.GRABBED_AT, now)
                .set(Downloads.DOWNLOADS.UPDATED_AT, now)
                .execute();
        return id;
    }

    private static void writeMinimalEpub(Path target, String title, String author, String lang) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write("""
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("content.opf"));
            String opf = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                        <dc:language>%s</dc:language>
                      </metadata>
                      <manifest><item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author, lang);
            zos.write(opf.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("ch1.xhtml"));
            zos.write("<html><body><p>Hello Yolk</p></body></html>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }
}
