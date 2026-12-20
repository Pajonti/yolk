package eu.pajonti.yolk.protocols.sharing;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.hardcover.HardcoverSyncService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class SharingAndHardcoverIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> tempDir.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> tempDir.resolve("books").toString());
        r.add("yolk.ingest-dir", () -> tempDir.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> tempDir.resolve("downloads").toString());
    }

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired OpenRssService rssService;
    @Autowired PublicShareService shareService;
    @Autowired HardcoverSyncService hardcoverService;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void openRssPasswordProtectedPublicSharesAndHardcoverGraphQlSyncWithBlacklists() throws Exception {
        // 1. Setup admin & sample EPUB
        var admin = userService.createRootUser("shareadmin", "Share Admin", "share@yolk.local", "ShareAdmin12345!");
        YolkPrincipal adminP = userService.toPrincipal(userService.findRecordById(admin.id()).orElseThrow(), null, YolkPrincipal.AuthSource.COOKIE);

        Path booksRoot = tempDir.resolve("books");
        Files.createDirectories(booksRoot);
        createSampleEpub(booksRoot.resolve("Solaris.epub"), "Solaris", "Stanislaw Lem");

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Share Lib", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(booksRoot.toString(), "EBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);
        String workId = readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(Works.WORKS.TITLE.eq("Solaris")).fetchOneInto(String.class);
        assertThat(workId).isNotBlank();

        // 2. Open RSS Feed (Podcasting 2.0 XML + preventIndexing + media stream)
        var feed = rssService.createFeed(adminP, new OpenRssService.CreateRssFeedRequest(
                "WORK", workId, "solaris-feed", "Solaris Open Feed", "Lem feed", "Share Admin", "share@yolk.local", true
        ));
        String rssXml = mockMvc.perform(get("/feed/" + feed.slug()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/rss+xml"))
                .andReturn().getResponse().getContentAsString();
        assertThat(rssXml).contains("Solaris Open Feed", "<itunes:block>yes</itunes:block>", "<podcast:locked>yes</podcast:locked>", "/feed/solaris-feed/media/");

        // 3. Password-protected Public Share (non-downloadable) + Expiry 410 Gone
        var protectedShare = shareService.createShare(adminP, new PublicShareService.CreatePublicShareRequest(
                "WORK", workId, "solaris-secret", "MySharePass!", false, Instant.now().plus(2, ChronoUnit.DAYS).toString()
        ));
        assertThat(protectedShare.passwordProtected()).isTrue();
        assertThat(protectedShare.accentColor()).startsWith("#");

        // Without cookie -> 401 password gate
        mockMvc.perform(get("/share/solaris-secret"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Password Required")));

        // Wrong password -> 401
        mockMvc.perform(post("/share/solaris-secret/unlock")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"Wrong\"}"))
                .andExpect(status().isUnauthorized());

        // Right password -> sets signed HttpOnly cookie
        var unlockRes = mockMvc.perform(post("/share/solaris-secret/unlock")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"MySharePass!\"}"))
                .andExpect(status().isOk())
                .andExpect(header().exists("Set-Cookie"))
                .andReturn();
        String setCookie = unlockRes.getResponse().getHeader("Set-Cookie");
        String cookieVal = setCookie.split(";", 2)[0].split("=", 2)[1];
        Cookie unlockCookie = new Cookie(shareService.unlockCookieName("solaris-secret"), cookieVal);

        // Unlocked page succeeds, stream succeeds, download blocked 403 (is_downloadable=0)
        mockMvc.perform(get("/share/solaris-secret").cookie(unlockCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Solaris")));
        mockMvc.perform(get("/share/solaris-secret/stream").cookie(unlockCookie))
                .andExpect(status().isOk());
        mockMvc.perform(get("/share/solaris-secret/download").cookie(unlockCookie))
                .andExpect(status().isForbidden());

        // Expired share -> 410 Gone
        shareService.createShare(adminP, new PublicShareService.CreatePublicShareRequest(
                "WORK", workId, "solaris-expired", null, true, Instant.now().minus(1, ChronoUnit.HOURS).toString()
        ));
        mockMvc.perform(get("/share/solaris-expired"))
                .andExpect(status().isGone());

        // 4. Hardcover.app GraphQL Sync (local mock HTTP server)
        List<String> graphqlRequests = new CopyOnWriteArrayList<>();
        HttpServer mockHc = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockHc.createContext("/graphql", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            graphqlRequests.add(reqBody);
            String respBody;
            if (reqBody.contains("SearchBooks")) {
                respBody = """
                        {"data":{"search":{"results":{"hits":[{"document":{"id":"4242","slug":"solaris","title":"Solaris","author_names":["Stanislaw Lem"]}}]}}}}
                        """;
            } else if (reqBody.contains("InsertJournal")) {
                respBody = """
                        {"data":{"insert_reading_journal":{"id":"hc-j-99"}}}
                        """;
            } else {
                respBody = """
                        {"data":{"insert_user_book":{"id":1},"update_user_book_read":{"id":2}}}
                        """;
            }
            byte[] out = respBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        mockHc.start();
        try {
            String hcUrl = "http://127.0.0.1:" + mockHc.getAddress().getPort() + "/graphql";
            settingsRegistry.updateBatch(Map.of("hardcover.api_url", hcUrl), "shareadmin");

            hardcoverService.updateSettings(adminP, new HardcoverSyncService.UpdateHardcoverSettingsInput(
                    "hc-secret-token", false, true, true, true
            ));

            // Auto-Fetch IDs -> populates match queue -> approve match -> writes work_identifiers
            var matches = hardcoverService.runAutoFetchIds(adminP, 10);
            assertThat(matches).hasSize(1);
            assertThat(matches.getFirst().candidateHardcoverId()).isEqualTo("4242");
            var approved = hardcoverService.reviewMatch(adminP, matches.getFirst().id(), true);
            assertThat(approved.status()).isEqualTo("APPROVED");

            // Add progress & notebook highlight
            String now = Instant.now().toString();
            writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, admin.id())
                    .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "READING")
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, 50.0)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, 4.5)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                    .execute();
            writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, UUID.randomUUID().toString())
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, admin.id())
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, workId)
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, "HIGHLIGHT")
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, "CFI")
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, "epubcfi(/6/2!/4/2)")
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, "We don't want to conquer the cosmos, we simply want to extend the boundaries of Earth.")
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.VERSION, 1)
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                    .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                    .execute();

            // Sync pushes BOTH progress and annotation
            var syncRes = hardcoverService.syncWork(adminP, workId);
            assertThat(syncRes.progressPushed()).isTrue();
            assertThat(syncRes.annotationsPushed()).isEqualTo(1);
            assertThat(graphqlRequests.stream().anyMatch(s -> s.contains("SyncUserBook"))).isTrue();
            assertThat(graphqlRequests.stream().anyMatch(s -> s.contains("InsertJournal"))).isTrue();

            // Blacklist progress & annotations -> next sync skips both!
            hardcoverService.updateWorkBlacklist(adminP, workId, new HardcoverSyncService.WorkBlacklistInput(true, true));
            var blacklistedRes = hardcoverService.syncWork(adminP, workId);
            assertThat(blacklistedRes.progressPushed()).isFalse();
            assertThat(blacklistedRes.annotationsPushed()).isEqualTo(0);
            assertThat(blacklistedRes.skippedReason()).contains("blacklisted");
        } finally {
            mockHc.stop(0);
        }
    }

    private static void createSampleEpub(Path target, String title, String author) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putEntry(zos, "mimetype", "application/epub+zip");
            putEntry(zos, "META-INF/container.xml", """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);
            putEntry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                      </metadata>
                      <manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author));
            putEntry(zos, "OEBPS/c1.xhtml", "<html><body><p>The ocean of Solaris thinks in waves.</p></body></html>");
        }
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
