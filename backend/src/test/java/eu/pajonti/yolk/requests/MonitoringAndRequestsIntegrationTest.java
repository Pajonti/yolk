package eu.pajonti.yolk.requests;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.acquisition.monitoring.MonitoringService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.ApiKeyService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class MonitoringAndRequestsIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase2-monreq-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/books"));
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

    @Autowired MockMvc mockMvc;
    @Autowired MonitoringService monitoringService;
    @Autowired RequestService requestService;
    @Autowired LibraryService libraryService;
    @Autowired UserService userService;
    @Autowired SessionService sessionService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void authorMonitoringFutureHoldsSeriesFillCalendarImportListAndDiscover() throws Exception {
        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Books", "BOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                null, null, null, List.of(new LibraryService.CreateRootInput(TEMP_ROOT.resolve("libraries/books").toString(), "ANY", true)), null
        ));

        String now = Instant.now().toString();
        String authorId = UUID.randomUUID().toString();
        writeDsl.insertInto(Contributors.CONTRIBUTORS)
                .set(Contributors.CONTRIBUTORS.ID, authorId)
                .set(Contributors.CONTRIBUTORS.NAME, "Brandon Sanderson")
                .set(Contributors.CONTRIBUTORS.SORT_NAME, "Sanderson, Brandon")
                .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, "brandon sanderson")
                .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                .execute();

        String futureDate = LocalDate.now().plusMonths(3).toString();
        String futureWorkId = insertWork(lib.id(), "Stormlight 6", futureDate, authorId, false);
        String pastWorkId = insertWork(lib.id(), "Way of Kings", "2010-08-31", authorId, false);
        String excludedWorkId = insertWork(lib.id(), "Excluded Volume", "2014-03-04", authorId, true);

        // Author monitoring mode = future -> places search hold ONLY on futureWorkId
        monitoringService.updateAuthorMonitoring(authorId, new MonitoringService.AuthorMonitoringInput(
                true, "future", 5, "EBOOK", null, null, "PREFER_UNABRIDGED", List.of("Michael Kramer")
        ));
        var discovery = monitoringService.runAuthorDiscovery();
        assertThat(discovery.authorsChecked()).isGreaterThanOrEqualTo(1);
        assertThat(monitoringService.listHolds()).anyMatch(h -> h.workId().equals(futureWorkId) && h.holdUntil().equals(futureDate));

        // Calendar includes the future held book
        var cal = monitoringService.getCalendar(LocalDate.now().toString(), LocalDate.now().plusYears(1).toString());
        assertThat(cal).anyMatch(c -> c.workId().equals(futureWorkId) && futureDate.equals(c.holdUntil()));

        // Series + 1-click Fill Series
        String seriesId = UUID.randomUUID().toString();
        writeDsl.insertInto(Series.SERIES)
                .set(Series.SERIES.ID, seriesId)
                .set(Series.SERIES.TITLE, "Stormlight Archive")
                .set(Series.SERIES.SORT_TITLE, "stormlight archive")
                .set(Series.SERIES.NORMALIZED_TITLE, "stormlight archive")
                .set(Series.SERIES.CREATED_AT, now)
                .set(Series.SERIES.UPDATED_AT, now)
                .execute();
        linkSeries(seriesId, pastWorkId, 1.0);
        linkSeries(seriesId, excludedWorkId, 2.0);
        linkSeries(seriesId, futureWorkId, 6.0);

        var fill = monitoringService.fillSeries(seriesId);
        assertThat(fill.markedWanted()).isEqualTo(2);
        assertThat(fill.skippedExcluded()).isEqualTo(1);

        // Import list sync with exclusion + Discover dismissal
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/list.json", ex -> {
            byte[] b = """
                    [
                      {"id":"ext-1","title":"Hyperion","author":"Dan Simmons","year":1989,"language":"en"},
                      {"id":"ext-2","title":"Excluded Book","author":"Nobody","year":2020,"language":"en"}
                    ]
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            monitoringService.addExclusion("CUSTOM_URL", "ext-2", "Excluded Book", "Nobody");
            var il = monitoringService.createImportList(new MonitoringService.UpsertImportListInput(
                    "SciFi Gems", "CUSTOM_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/list.json",
                    null, lib.id(), "EBOOK", 24, true, true
            ));
            var syncRes = monitoringService.syncImportList(il.id());
            assertThat(syncRes.get("ok")).isEqualTo(true);
            assertThat(syncRes.get("added")).isEqualTo(1);
            assertThat(syncRes.get("skippedExcluded")).isEqualTo(1);

            var admin = userService.createRootUser("monadmin", "Mon Admin", "monadmin@yolk.local", "SuperSecret123!");
            var recs = monitoringService.listDiscover(admin.id());
            assertThat(recs).anyMatch(r -> r.title().equals("Hyperion"));

            monitoringService.dismissRecommendation(admin.id(), "AUTHOR", "Dan Simmons");
            assertThat(monitoringService.listDiscover(admin.id())).noneMatch(r -> r.title().equals("Hyperion"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requesterIsolationPendingCapTriStateAutoApproveDailyQuotaFormatWideningAndForUserDelegation() throws Exception {
        // Ensure admin & library exist
        if (writeDsl.selectCount().from(Libraries.LIBRARIES).fetchOneInto(Integer.class) == 0) {
            libraryService.create(new LibraryService.CreateLibraryInput(
                    "ReqLib", "BOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                    null, null, null, List.of(new LibraryService.CreateRootInput(TEMP_ROOT.resolve("libraries/books").toString(), "ANY", true)), null
            ));
        }
        String libId = writeDsl.select(Libraries.LIBRARIES.ID).from(Libraries.LIBRARIES).limit(1).fetchOneInto(String.class);
        String duneId = insertWork(libId, "Dune Messiah", "1969-10-15", null, false);

        var admin = userService.isInitialized()
                ? userService.createUser("reqadmin", "Req Admin", "reqadmin@yolk.local", "AdminPass123!", RolePreset.ADMIN, null, "LOCAL", null, null)
                : userService.createRootUser("reqadmin", "Req Admin", "reqadmin@yolk.local", "AdminPass123!");
        var requester = userService.createUser("alice_req", "Alice Req", "alice@yolk.local", "RequesterPass123!", RolePreset.REQUESTER, null, "LOCAL", null, null);
        var requesterRec = userService.findRecordById(requester.id()).orElseThrow();

        var reqSession = sessionService.createSession(requesterRec, false, "127.0.0.1", "JUnit");
        Cookie sessionCookie = new Cookie(SessionService.COOKIE_SESSION, reqSession.accessCookieValue());
        Cookie csrfCookie = new Cookie(SessionService.COOKIE_CSRF, reqSession.csrfTokenValue());

        // 1. Cloisonné REQUESTER is BLOCKED (403) from /api/v1/works, ALLOWED (200) on /api/v1/requests/search!
        mockMvc.perform(get("/api/v1/works").cookie(sessionCookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/requests/search").param("q", "Dune Messiah").param("includeExternal", "false").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Dune Messiah"))
                .andExpect(jsonPath("$[0].alreadyInCatalog").value(true));

        // 2. Pending cap enforcement (max_pending_per_user = 2)
        settingsRegistry.updateBatch(Map.of("requests.max_pending_per_user", "2"), "test");
        for (int i = 1; i <= 2; i++) {
            mockMvc.perform(post("/api/v1/requests")
                            .cookie(sessionCookie, csrfCookie)
                            .header("X-CSRF-Token", reqSession.csrfTokenValue())
                            .header("X-Requested-With", "yolk-ui")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"kind\":\"BOOK\",\"title\":\"Pending Book " + i + "\",\"mediaMode\":\"EBOOK\",\"language\":\"fr\"}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.status").value("PENDING"));
        }
        mockMvc.perform(post("/api/v1/requests")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", reqSession.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"BOOK\",\"title\":\"Pending Book 3\",\"mediaMode\":\"EBOOK\",\"language\":\"fr\"}"))
                .andExpect(status().isTooManyRequests());

        // 3. Tri-state auto-approve = true + UTC daily quota = 1 + Format Widening (EBOOK -> BOTH without duplicating Work!)
        settingsRegistry.updateBatch(Map.of("requests.max_pending_per_user", "25"), "test");
        writeDsl.update(Users.USERS)
                .set(Users.USERS.AUTO_APPROVE_REQUESTS, 1)
                .set(Users.USERS.AUTO_APPROVE_DAILY_LIMIT, 1)
                .where(Users.USERS.ID.eq(requester.id()))
                .execute();

        int worksBefore = writeDsl.selectCount().from(Works.WORKS).fetchOneInto(Integer.class);
        // 1st auto-approved request asks for AUDIOBOOK of existing EBOOK "Dune Messiah" -> widens mediaMode to BOTH!
        mockMvc.perform(post("/api/v1/requests")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", reqSession.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"BOOK\",\"title\":\"Dune Messiah\",\"mediaMode\":\"AUDIOBOOK\",\"language\":\"fr\",\"existingWorkId\":\"" + duneId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.autoApproved").value(true))
                .andExpect(jsonPath("$.workId").value(duneId));

        assertThat(writeDsl.selectCount().from(Works.WORKS).fetchOneInto(Integer.class)).isEqualTo(worksBefore);
        String widenedMode = writeDsl.select(Works.WORKS.MEDIA_MODE).from(Works.WORKS).where(Works.WORKS.ID.eq(duneId)).fetchOneInto(String.class);
        assertThat(widenedMode).isEqualTo("BOTH");

        // 2nd request same UTC day exceeds daily quota (1) -> falls back to PENDING!
        mockMvc.perform(post("/api/v1/requests")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", reqSession.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"BOOK\",\"title\":\"Children of Dune\",\"mediaMode\":\"EBOOK\",\"language\":\"fr\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.autoApproved").value(false));

        // 4. Delegated `forUser` API key request (Seerr / external portal integration)
        var apiKey = apiKeyService.createKey(admin.id(), admin.id(), "SeerrPortal", "Seerr", null);
        mockMvc.perform(post("/api/v1/requests")
                        .header("X-Api-Key", apiKey.rawSecret())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"BOOK\",\"title\":\"God Emperor of Dune\",\"authorName\":\"Frank Herbert\",\"mediaMode\":\"EBOOK\",\"forUser\":\"bob_seerr\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requestedForUsername").value("bob_seerr"))
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    private String insertWork(String libraryId, String title, String publishedDate, String authorId, boolean excluded) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, id)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, libraryId)
                .set(Works.WORKS.MEDIA_MODE, "EBOOK")
                .set(Works.WORKS.TITLE, title)
                .set(Works.WORKS.SORT_TITLE, title.toLowerCase())
                .set(Works.WORKS.PUBLISHED_DATE, publishedDate)
                .set(Works.WORKS.EXCLUDED, excluded ? 1 : 0)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();
        if (authorId != null) {
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, id)
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, authorId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, "AUTHOR")
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, 0)
                    .execute();
        }
        return id;
    }

    private void linkSeries(String seriesId, String workId, double num) {
        writeDsl.insertInto(WorkSeries.WORK_SERIES)
                .set(WorkSeries.WORK_SERIES.WORK_ID, workId)
                .set(WorkSeries.WORK_SERIES.SERIES_ID, seriesId)
                .set(WorkSeries.WORK_SERIES.POSITION_STR, String.valueOf((int) num))
                .set(WorkSeries.WORK_SERIES.POSITION_NUM, num)
                .execute();
    }
}
