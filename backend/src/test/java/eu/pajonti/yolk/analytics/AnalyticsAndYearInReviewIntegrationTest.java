package eu.pajonti.yolk.analytics;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.ConsumptionSessions;
import eu.pajonti.yolk.jooq.tables.ConversionJobs;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.FormatSniffer;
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

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnalyticsAndYearInReviewIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-analytics-test-");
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
    @Autowired WorkUpsertService workUpsertService;
    @Autowired CatalogService catalogService;
    @Autowired CoverStorageService coverStorage;
    @Autowired AnalyticsService analyticsService;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    YolkPrincipal admin;
    LibraryService.LibraryView library;
    Path libRoot;
    int year = LocalDate.now(ZoneOffset.UTC).getYear();

    @BeforeAll
    void setup() throws Exception {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        admin = userService.toPrincipal(userService.findRecordByUsername("admin").orElseThrow(), "s1", YolkPrincipal.AuthSource.COOKIE);

        libRoot = TEMP_ROOT.resolve("libraries/books");
        Files.createDirectories(libRoot);
        library = libraryService.create(new LibraryService.CreateLibraryInput(
                "Analytics Library", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                "book", "BOOK", false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(libRoot.toString(), "ANY", true)),
                null
        ));

        // Seed 3 works (2 read in series order, 1 abandoned at 35%) + covers
        String w1 = seedWork("dune1.epub", "Dune", "Frank Herbert", "Dune Chronicles", "1", 412, "Sci-Fi");
        String w2 = seedWork("dune2.epub", "Dune Messiah", "Frank Herbert", "Dune Chronicles", "2", 330, "Sci-Fi");
        String w3 = seedWork("drop.epub", "Long Treatise", "Some Author", null, null, 800, "Philosophy");

        var cov = coverStorage.generateProceduralCover(w1, CoverStorageService.CoverSlot.BOOK, "Dune", "Frank Herbert", "Dune", "emerald");
        writeDsl.update(Works.WORKS).set(Works.WORKS.BOOK_COVER_PATH, cov.relativePath()).set(Works.WORKS.BOOK_COVER_HASH, cov.hash())
                .where(Works.WORKS.ID.eq(w1)).execute();

        String d1 = year + "-01-15T22:00:00Z";
        String d2 = year + "-02-10T22:30:00Z";
        insertProgress(w1, "READ", 100.0, 5.0, d1);
        insertProgress(w2, "READ", 100.0, 4.0, d2);
        insertProgress(w3, "ABANDONED", 35.0, 2.0, null);

        // Seed 3-day reading streak ending today + night-owl sessions
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        for (int i = 0; i < 3; i++) {
            LocalDate day = today.minusDays(i);
            writeDsl.insertInto(ConsumptionSessions.CONSUMPTION_SESSIONS)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ID, UUID.randomUUID().toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.USER_ID, admin.userId())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_TYPE, "WORK")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.ITEM_ID, w1)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.MEDIA_TYPE, i == 0 ? "AUDIOBOOK" : "EBOOK")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PLAY_METHOD, "WEB_READER")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.START_TIME, day + "T22:15:00Z")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.END_TIME, day + "T23:00:00Z")
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DURATION_SECONDS, 2700)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.PROGRESS_DELTA, 10.0)
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DATE_YMD, day.toString())
                    .set(ConsumptionSessions.CONSUMPTION_SESSIONS.DAY_OF_WEEK, day.getDayOfWeek().getValue())
                    .execute();
        }

        // Seed a conversion job for Sankey
        String now = today + "T12:00:00Z";
        writeDsl.insertInto(ConversionJobs.CONVERSION_JOBS)
                .set(ConversionJobs.CONVERSION_JOBS.ID, UUID.randomUUID().toString())
                .set(ConversionJobs.CONVERSION_JOBS.JOB_TYPE, "CONVERT")
                .set(ConversionJobs.CONVERSION_JOBS.WORK_ID, w1)
                .set(ConversionJobs.CONVERSION_JOBS.SOURCE_FORMAT, "MOBI")
                .set(ConversionJobs.CONVERSION_JOBS.TARGET_FORMAT, "EPUB")
                .set(ConversionJobs.CONVERSION_JOBS.STATUS, "COMPLETED")
                .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, 100)
                .set(ConversionJobs.CONVERSION_JOBS.RUN_AFTER, now)
                .set(ConversionJobs.CONVERSION_JOBS.CREATED_AT, now)
                .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, now)
                .execute();

        // Trigger real searches (1 hit, 1 zero-result) -> 50% search success rate
        catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                "Dune", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, "added_at", "desc", null, null, 20
        ));
        catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                "NonExistentQueryXYZ", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, "added_at", "desc", null, null, 20
        ));
    }

    @Test
    void computesPersonalAnalyticsReadingDnaGoalsAndRenders800x800YearInReviewPng() throws Exception {
        var goal = analyticsService.upsertGoal(admin, year, new AnalyticsService.UpsertReadingGoalRequest(12, 50.0, 4000));
        assertThat(goal.targetBooks()).isEqualTo(12);
        assertThat(goal.actualBooks()).isEqualTo(2);

        var pa = analyticsService.getPersonalAnalytics(admin, year);
        assertThat(pa.booksFinishedYear()).isEqualTo(2);
        assertThat(pa.totalPagesYear()).isEqualTo(742);
        assertThat(pa.currentStreakDays()).isGreaterThanOrEqualTo(3);
        assertThat(pa.longestStreakDays()).isGreaterThanOrEqualTo(3);
        assertThat(pa.heatmap52Weeks()).hasSize(364);
        assertThat(pa.circadian24h()).hasSize(24);
        assertThat(pa.abandonedCount()).isEqualTo(1);
        assertThat(pa.avgDropOffPercent()).isEqualTo(35.0);
        assertThat(pa.readingDna().seriesOrderScore()).isEqualTo(100);
        assertThat(pa.readingDna().nightOwl()).isEqualTo(100);
        assertThat(pa.readingDna().audioMix()).isGreaterThan(0);

        var yir = analyticsService.getYearInReview(admin, year);
        assertThat(yir.booksFinished()).isEqualTo(2);
        assertThat(yir.topAuthors()).isNotEmpty();
        assertThat(yir.topAuthors().getFirst().label()).isEqualTo("Frank Herbert");

        // Verify all 3 PNG card variants have valid PNG magic signature & exact 800x800 dimensions
        for (String variant : List.of("emerald", "editorial", "midnight")) {
            byte[] png = analyticsService.renderYearInReviewPng(admin, year, variant);
            assertThat(png.length).isGreaterThan(5000);
            assertThat(png[0]).isEqualTo((byte) 0x89);
            assertThat(png[1]).isEqualTo((byte) 0x50);
            assertThat(png[2]).isEqualTo((byte) 0x4E);
            assertThat(png[3]).isEqualTo((byte) 0x47);
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(png));
            assertThat(decoded.getWidth()).isEqualTo(800);
            assertThat(decoded.getHeight()).isEqualTo(800);
        }
    }

    @Test
    void computesAdminAnalyticsSankeySearchSuccessAndCsvExport() {
        var adminView = analyticsService.getAdminAnalytics(admin);
        assertThat(adminView.totalWorks()).isEqualTo(3);
        assertThat(adminView.catalogGrowth24m()).hasSize(24);
        assertThat(adminView.conversionSankey()).hasSize(1);
        assertThat(adminView.conversionSankey().getFirst().sourceFormat()).isEqualTo("MOBI");
        assertThat(adminView.conversionSankey().getFirst().targetFormat()).isEqualTo("EPUB");
        assertThat(adminView.searchSuccess().totalSearches()).isEqualTo(2);
        assertThat(adminView.searchSuccess().successRatePercent()).isEqualTo(50.0);
        assertThat(adminView.accessChannels()).hasSize(6);

        String csv = analyticsService.exportAdminCsv(admin);
        assertThat(csv).contains("section,key,metric_1,metric_2");
        assertThat(csv).contains("summary,total_works,3");
        assertThat(csv).contains("conversion,MOBI->EPUB,1,0");
    }

    private String seedWork(String file, String title, String author, String series, String pos, int pages, String tag) throws Exception {
        Path p = libRoot.resolve(file);
        Files.writeString(p, "content-" + file);
        ExtractedMetadata m = new ExtractedMetadata();
        m.setTitle(title);
        m.addAuthor(author);
        if (series != null) {
            m.setSeriesName(series);
            m.setSeriesPositionStr(pos);
        }
        m.setPageCount(pages);
        m.addTag(tag);
        m.setLanguage("en");
        return workUpsertService.upsertFileWork(library.id(), library.roots().getFirst().id(), null,
                p, file, FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, m);
    }

    private void insertProgress(String workId, String status, double pct, Double rating, String finishedAt) {
        String now = year + "-03-01T10:00:00Z";
        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, admin.userId())
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, status)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, rating)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, finishedAt)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
    }
}
