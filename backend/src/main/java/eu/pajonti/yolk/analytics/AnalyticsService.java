package eu.pajonti.yolk.analytics;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.AbsTokens;
import eu.pajonti.yolk.jooq.tables.AuditLogs;
import eu.pajonti.yolk.jooq.tables.ConsumptionSessions;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.ConversionJobs;
import eu.pajonti.yolk.jooq.tables.KoboUserSettings;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.ProtocolCredentials;
import eu.pajonti.yolk.jooq.tables.ReadingGoals;
import eu.pajonti.yolk.jooq.tables.SearchEvents;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.UserFileProgress;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.ConsumptionSessionsRecord;
import eu.pajonti.yolk.jooq.tables.records.ReadingGoalsRecord;
import eu.pajonti.yolk.jooq.tables.records.UserWorkProgressRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Unified Personal & Admin Analytics Center (REQ-11-02):
 * - Personal: 52w heatmap, streaks, 24h circadian clock, preferred days, velocity, rating distribution,
 *   Drop-Off, TBR, series progress, Finish Funnel, 8-axis Reading DNA Radar (incl. seriesOrderScore),
 *   Annual Reading Goals (pace delta) & Year-in-Review 800x800 server-side Java2D PNG (3 variants).
 * - Admin: 24-month catalog growth, storage by format/library, languages, metadata health score,
 *   Conversion Sankey flows, Search Success Rate, Access Channels, Login Failed/GeoIP & CSV export.
 */
@Service
public class AnalyticsService {

    public record HeatmapDay(String dateYmd, int minutes, int sessions, int intensity) {}
    public record HourBucket(int hour, int minutes, int sessions) {}
    public record DayOfWeekBucket(int dayOfWeek, String label, int minutes, int sessions) {}
    public record MonthlyVelocity(int month, int booksFinished, double hours, int pages) {}
    public record RatingBucket(int stars, long count) {}
    public record DropOffBucket(String range, long count) {}
    public record SeriesProgressItem(String seriesId, String title, int totalOwned, int readCount, double percentComplete) {}
    public record FinishFunnel(long ownedTotal, long startedCount, long pastHalfwayCount, long finishedCount, double completionRatePercent) {}

    public record ReadingDnaView(
            int pace,
            int consistency,
            int genreDiversity,
            int completionRate,
            int audioMix,
            int nightOwl,
            int seriesOrderScore,
            int deepReader,
            String archetype
    ) {}

    public record ReadingGoalView(
            int year,
            int targetBooks,
            double targetHours,
            int targetPages,
            int actualBooks,
            double actualHours,
            int actualPages,
            double expectedBooksByToday,
            double booksPaceDelta,
            String paceStatus
    ) {}

    public record UpsertReadingGoalRequest(int targetBooks, double targetHours, int targetPages) {}

    public record PersonalAnalyticsView(
            int year,
            long booksFinishedYear,
            long booksFinishedTotal,
            long booksReading,
            double totalHoursYear,
            long totalPagesYear,
            double avgRating,
            int currentStreakDays,
            int longestStreakDays,
            long tbrCount,
            double tbrEstimatedMonths,
            double avgDropOffPercent,
            long abandonedCount,
            List<HeatmapDay> heatmap52Weeks,
            List<HourBucket> circadian24h,
            List<DayOfWeekBucket> preferredDays,
            List<MonthlyVelocity> monthlyVelocity,
            List<RatingBucket> ratingDistribution,
            List<DropOffBucket> dropOffBuckets,
            List<SeriesProgressItem> seriesProgress,
            FinishFunnel finishFunnel,
            ReadingDnaView readingDna,
            ReadingGoalView goal
    ) {}

    public record TopCountItem(String label, long count) {}

    public record YearInReviewView(
            int year,
            String username,
            long booksFinished,
            double hoursConsumed,
            long pagesRead,
            int longestStreakDays,
            double avgRating,
            int favoriteHour,
            String dnaArchetype,
            List<TopCountItem> topAuthors,
            List<TopCountItem> topGenres,
            String highestRatedTitle,
            List<String> coverWorkIds
    ) {}

    public record GrowthPoint(String yearMonth, long addedCount, long cumulativeTotal) {}
    public record FormatStorageItem(String format, long fileCount, long totalBytes) {}
    public record LibraryStorageItem(String libraryId, String libraryName, long workCount, long totalBytes) {}
    public record SankeyFlowItem(String sourceFormat, String targetFormat, long totalCount, long completedCount, long failedCount) {}
    public record MetadataHealthView(
            double overallScorePercent,
            long totalWorks,
            long missingCover,
            long missingDescription,
            long missingIsbn,
            long missingAuthor,
            long missingYear
    ) {}
    public record SearchSuccessView(
            long totalSearches,
            long successfulSearches,
            long zeroResultSearches,
            double successRatePercent,
            List<TopCountItem> topQueries,
            List<TopCountItem> topZeroResultQueries
    ) {}
    public record ChannelUsageItem(String channel, long activeCount) {}
    public record SecurityAnalyticsView(
            long loginSuccess30d,
            long loginFailed30d,
            List<TopCountItem> topFailedIps,
            List<TopCountItem> topCountries
    ) {}

    public record AdminAnalyticsView(
            long totalWorks,
            long totalFiles,
            long totalStorageBytes,
            long totalUsers,
            List<GrowthPoint> catalogGrowth24m,
            List<FormatStorageItem> storageByFormat,
            List<LibraryStorageItem> storageByLibrary,
            List<TopCountItem> languages,
            MetadataHealthView metadataHealth,
            List<SankeyFlowItem> conversionSankey,
            SearchSuccessView searchSuccess,
            List<ChannelUsageItem> accessChannels,
            SecurityAnalyticsView security
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;
    private final CoverStorageService coverStorage;

    public AnalyticsService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogSecurityScope securityScope,
            CoverStorageService coverStorage
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.securityScope = securityScope;
        this.coverStorage = coverStorage;
    }

    // =========================================================================
    // 1. Personal Analytics, Reading DNA & Annual Reading Goals
    // =========================================================================

    public PersonalAnalyticsView getPersonalAnalytics(YolkPrincipal principal, Integer requestedYear) {
        requireOwnStats(principal);
        int year = (requestedYear != null && requestedYear >= 2000 && requestedYear <= 2100)
                ? requestedYear : LocalDate.now(ZoneOffset.UTC).getYear();
        String userId = principal.userId();
        String yearPrefix = year + "-";

        List<UserWorkProgressRecord> allProgress = readDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId))
                .fetch();

        Map<String, Integer> pageCountByWork = readDsl.select(Works.WORKS.ID, Works.WORKS.PAGE_COUNT)
                .from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull())
                .fetchMap(Works.WORKS.ID, Works.WORKS.PAGE_COUNT);

        long booksFinishedTotal = 0, booksFinishedYear = 0, booksReading = 0, tbrCount = 0, abandonedCount = 0;
        long totalPagesYear = 0;
        double ratingSum = 0.0;
        int ratingCount = 0;
        double dropOffSum = 0.0;
        int dropOffCount = 0;
        long[] ratingBuckets = new long[5];
        long[] dropBuckets = new long[4]; // 0-25, 25-50, 50-75, 75-100
        int[] monthlyBooks = new int[12];
        int[] monthlyPages = new int[12];
        Set<String> finishedWorkIds = new HashSet<>();

        for (var p : allProgress) {
            String st = p.getReadStatus() == null ? "UNSET" : p.getReadStatus();
            double pct = p.getProgressPercent() == null ? 0.0 : p.getProgressPercent();
            if ("READ".equals(st)) {
                booksFinishedTotal++;
                finishedWorkIds.add(p.getWorkId());
                String df = p.getDateFinished() != null ? p.getDateFinished() : p.getUpdatedAt();
                if (df != null && df.startsWith(yearPrefix)) {
                    booksFinishedYear++;
                    int pages = pageCountByWork.getOrDefault(p.getWorkId(), 250) != null
                            ? pageCountByWork.getOrDefault(p.getWorkId(), 250) : 250;
                    totalPagesYear += pages;
                    int monthIdx = extractMonthIndex(df);
                    if (monthIdx >= 0 && monthIdx < 12) {
                        monthlyBooks[monthIdx]++;
                        monthlyPages[monthIdx] += pages;
                    }
                }
            } else if ("READING".equals(st) || "RE_READING".equals(st)) {
                booksReading++;
            } else if ("UNREAD".equals(st) || "UNSET".equals(st)) {
                tbrCount++;
            } else if ("ABANDONED".equals(st) || "PAUSED".equals(st) || "WONT_READ".equals(st)) {
                abandonedCount++;
                dropOffSum += pct;
                dropOffCount++;
                int bIdx = pct < 25 ? 0 : (pct < 50 ? 1 : (pct < 75 ? 2 : 3));
                dropBuckets[bIdx]++;
            }

            if (p.getPersonalRating() != null && p.getPersonalRating() > 0) {
                ratingSum += p.getPersonalRating();
                ratingCount++;
                int starIdx = Math.clamp((int) Math.round(p.getPersonalRating()) - 1, 0, 4);
                ratingBuckets[starIdx]++;
            }
        }

        // Count visible works not yet touched as part of TBR/owned
        Long ownedVisible = readDsl.selectCount().from(Works.WORKS)
                .where(securityScope.visibleWorksCondition(principal))
                .fetchOne(0, Long.class);
        long ownedTotal = ownedVisible == null ? 0L : ownedVisible;
        long untouched = Math.max(0L, ownedTotal - allProgress.size());
        tbrCount += untouched;

        // Consumption sessions (all for streaks & 52w heatmap, plus year filter)
        List<ConsumptionSessionsRecord> sessions = readDsl.selectFrom(ConsumptionSessions.CONSUMPTION_SESSIONS)
                .where(ConsumptionSessions.CONSUMPTION_SESSIONS.USER_ID.eq(userId))
                .fetch();

        Map<String, int[]> dayAgg = new HashMap<>(); // dateYmd -> [seconds, count]
        int[] hourSeconds = new int[24];
        int[] hourCounts = new int[24];
        int[] dowSeconds = new int[7]; // 0=Mon .. 6=Sun
        int[] dowCounts = new int[7];
        double[] monthlySec = new double[12];
        long yearSeconds = 0L;
        long totalAudioSeconds = 0L;
        long totalAllSeconds = 0L;
        long nightOwlSeconds = 0L;

        for (var s : sessions) {
            int dur = s.getDurationSeconds() == null ? 0 : Math.max(0, s.getDurationSeconds());
            totalAllSeconds += dur;
            if ("AUDIOBOOK".equalsIgnoreCase(s.getMediaType()) || "PODCAST".equalsIgnoreCase(s.getMediaType())) {
                totalAudioSeconds += dur;
            }
            if (s.getDateYmd() != null) {
                int[] agg = dayAgg.computeIfAbsent(s.getDateYmd(), k -> new int[2]);
                agg[0] += dur;
                agg[1] += 1;
                if (s.getDateYmd().startsWith(yearPrefix)) {
                    yearSeconds += dur;
                    int m = extractMonthIndex(s.getDateYmd());
                    if (m >= 0 && m < 12) monthlySec[m] += dur;
                }
            }
            int hour = extractHourUtc(s.getStartTime());
            hourSeconds[hour] += dur;
            hourCounts[hour]++;
            if (hour >= 21 || hour <= 4) {
                nightOwlSeconds += dur;
            }
            int dow = s.getDayOfWeek() == null ? 1 : Math.clamp(s.getDayOfWeek(), 1, 7);
            dowSeconds[dow - 1] += dur;
            dowCounts[dow - 1]++;
        }

        // 52-week Heatmap (last 364 days ending today UTC)
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate start52w = today.minusDays(363);
        List<HeatmapDay> heatmap = new ArrayList<>(364);
        int activeWeeksCount = 0;
        Set<Integer> activeWeekIndexes = new HashSet<>();
        for (int i = 0; i < 364; i++) {
            LocalDate d = start52w.plusDays(i);
            String ymd = d.toString();
            int[] agg = dayAgg.get(ymd);
            int mins = agg == null ? 0 : (int) Math.round(agg[0] / 60.0);
            int cnt = agg == null ? 0 : agg[1];
            int intensity = mins <= 0 ? 0 : (mins < 15 ? 1 : (mins < 45 ? 2 : (mins < 90 ? 3 : 4)));
            if (mins > 0) activeWeekIndexes.add(i / 7);
            heatmap.add(new HeatmapDay(ymd, mins, cnt, intensity));
        }
        activeWeeksCount = activeWeekIndexes.size();

        int[] streaks = computeStreaks(dayAgg.keySet(), today);
        int currentStreak = streaks[0];
        int longestStreak = streaks[1];

        List<HourBucket> circadian = new ArrayList<>(24);
        for (int h = 0; h < 24; h++) {
            circadian.add(new HourBucket(h, (int) Math.round(hourSeconds[h] / 60.0), hourCounts[h]));
        }

        String[] dowLabels = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
        List<DayOfWeekBucket> preferredDays = new ArrayList<>(7);
        for (int d = 0; d < 7; d++) {
            preferredDays.add(new DayOfWeekBucket(d + 1, dowLabels[d], (int) Math.round(dowSeconds[d] / 60.0), dowCounts[d]));
        }

        List<MonthlyVelocity> velocity = new ArrayList<>(12);
        for (int m = 0; m < 12; m++) {
            velocity.add(new MonthlyVelocity(m + 1, monthlyBooks[m], round1(monthlySec[m] / 3600.0), monthlyPages[m]));
        }

        List<RatingBucket> ratingDist = new ArrayList<>(5);
        for (int s = 0; s < 5; s++) ratingDist.add(new RatingBucket(s + 1, ratingBuckets[s]));

        List<DropOffBucket> dropOffList = List.of(
                new DropOffBucket("0-25%", dropBuckets[0]),
                new DropOffBucket("25-50%", dropBuckets[1]),
                new DropOffBucket("50-75%", dropBuckets[2]),
                new DropOffBucket("75-100%", dropBuckets[3])
        );

        // Series progress
        List<SeriesProgressItem> seriesProg = computeSeriesProgress(userId);

        // Finish Funnel
        long startedCount = allProgress.stream()
                .filter(p -> (p.getProgressPercent() != null && p.getProgressPercent() > 0) || !"UNSET".equals(p.getReadStatus()) && !"UNREAD".equals(p.getReadStatus()))
                .count();
        long pastHalfway = allProgress.stream()
                .filter(p -> (p.getProgressPercent() != null && p.getProgressPercent() >= 50.0) || "READ".equals(p.getReadStatus()))
                .count();
        double completionPct = startedCount == 0 ? 0.0 : round1((booksFinishedTotal * 100.0) / startedCount);
        FinishFunnel funnel = new FinishFunnel(ownedTotal, startedCount, pastHalfway, booksFinishedTotal, completionPct);

        // 8-Axis Reading DNA Radar (incl. seriesOrderScore!)
        int seriesOrderScore = computeSeriesOrderScore(userId);
        long distinctGenres = finishedWorkIds.isEmpty() ? 0L : readDsl.select(DSL.countDistinct(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.in(finishedWorkIds))
                .fetchOne(0, Long.class);
        Long notesCount = readDsl.selectCount().from(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(userId))
                .fetchOne(0, Long.class);

        int paceAxis = clamp100((int) Math.round((booksFinishedYear / 24.0) * 100.0));
        int consistencyAxis = clamp100((int) Math.round(((activeWeeksCount / 52.0) * 70.0) + Math.min(30.0, longestStreak * 2.0)));
        int genreAxis = clamp100((int) Math.min(100, distinctGenres * 12));
        int completionAxis = clamp100((int) Math.round(completionPct));
        int audioAxis = totalAllSeconds == 0 ? 0 : clamp100((int) Math.round((totalAudioSeconds * 100.0) / totalAllSeconds));
        int nightOwlAxis = totalAllSeconds == 0 ? 0 : clamp100((int) Math.round((nightOwlSeconds * 100.0) / totalAllSeconds));
        double avgPages = booksFinishedYear == 0 ? 0.0 : (double) totalPagesYear / booksFinishedYear;
        int deepReaderAxis = clamp100((int) Math.round(Math.min(70.0, (avgPages / 500.0) * 70.0) + Math.min(30.0, (notesCount == null ? 0 : notesCount) * 3.0)));
        String archetype = computeArchetype(paceAxis, consistencyAxis, genreAxis, audioAxis, nightOwlAxis, seriesOrderScore, deepReaderAxis);

        ReadingDnaView dna = new ReadingDnaView(
                paceAxis, consistencyAxis, genreAxis, completionAxis, audioAxis, nightOwlAxis, seriesOrderScore, deepReaderAxis, archetype
        );

        double totalHoursYear = round1(yearSeconds / 3600.0);
        double avgRating = ratingCount == 0 ? 0.0 : round2(ratingSum / ratingCount);
        double avgDropOff = dropOffCount == 0 ? 0.0 : round1(dropOffSum / dropOffCount);
        double booksPerMonth = booksFinishedYear > 0 ? Math.max(0.25, booksFinishedYear / Math.max(1.0, today.getMonthValue())) : 0.0;
        double tbrMonths = booksPerMonth <= 0.0 ? 0.0 : round1(tbrCount / booksPerMonth);

        ReadingGoalView goal = buildGoalView(userId, year, (int) booksFinishedYear, totalHoursYear, (int) totalPagesYear);

        return new PersonalAnalyticsView(
                year, booksFinishedYear, booksFinishedTotal, booksReading, totalHoursYear, totalPagesYear,
                avgRating, currentStreak, longestStreak, tbrCount, tbrMonths, avgDropOff, abandonedCount,
                heatmap, circadian, preferredDays, velocity, ratingDist, dropOffList, seriesProg, funnel, dna, goal
        );
    }

    public ReadingGoalView getGoal(YolkPrincipal principal, int year) {
        requireOwnStats(principal);
        PersonalAnalyticsView pa = getPersonalAnalytics(principal, year);
        return pa.goal();
    }

    @Transactional
    public ReadingGoalView upsertGoal(YolkPrincipal principal, int year, UpsertReadingGoalRequest req) {
        requireOwnStats(principal);
        int safeYear = Math.clamp(year, 2000, 2100);
        int tBooks = Math.max(0, req.targetBooks());
        double tHours = Math.max(0.0, req.targetHours());
        int tPages = Math.max(0, req.targetPages());
        String now = Instant.now().toString();

        writeDsl.insertInto(ReadingGoals.READING_GOALS)
                .set(ReadingGoals.READING_GOALS.ID, UUID.randomUUID().toString())
                .set(ReadingGoals.READING_GOALS.USER_ID, principal.userId())
                .set(ReadingGoals.READING_GOALS.YEAR, safeYear)
                .set(ReadingGoals.READING_GOALS.TARGET_BOOKS, tBooks)
                .set(ReadingGoals.READING_GOALS.TARGET_HOURS, tHours)
                .set(ReadingGoals.READING_GOALS.TARGET_PAGES, tPages)
                .set(ReadingGoals.READING_GOALS.CREATED_AT, now)
                .set(ReadingGoals.READING_GOALS.UPDATED_AT, now)
                .onConflict(ReadingGoals.READING_GOALS.USER_ID, ReadingGoals.READING_GOALS.YEAR)
                .doUpdate()
                .set(ReadingGoals.READING_GOALS.TARGET_BOOKS, tBooks)
                .set(ReadingGoals.READING_GOALS.TARGET_HOURS, tHours)
                .set(ReadingGoals.READING_GOALS.TARGET_PAGES, tPages)
                .set(ReadingGoals.READING_GOALS.UPDATED_AT, now)
                .execute();

        PersonalAnalyticsView pa = getPersonalAnalytics(principal, safeYear);
        return buildGoalViewOn(writeDsl, principal.userId(), safeYear, (int) pa.booksFinishedYear(), pa.totalHoursYear(), (int) pa.totalPagesYear());
    }

    // =========================================================================
    // 2. Year-in-Review Data & Server-Side 800x800 Java2D PNG (3 Variants)
    // =========================================================================

    public YearInReviewView getYearInReview(YolkPrincipal principal, int year) {
        requireOwnStats(principal);
        PersonalAnalyticsView pa = getPersonalAnalytics(principal, year);
        String userId = principal.userId();
        String yearPrefix = year + "-";

        List<String> finishedIds = readDsl.select(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .from(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.eq("READ"))
                        .and(DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT).like(yearPrefix + "%")))
                .fetchInto(String.class);

        List<TopCountItem> topAuthors = finishedIds.isEmpty() ? List.of() : readDsl.select(Contributors.CONTRIBUTORS.NAME, DSL.count())
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.in(finishedIds)
                        .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .groupBy(Contributors.CONTRIBUTORS.NAME)
                .orderBy(DSL.count().desc())
                .limit(5)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));

        List<TopCountItem> topGenres = finishedIds.isEmpty() ? List.of() : readDsl.select(Taxonomies.TAXONOMIES.NAME, DSL.count())
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.in(finishedIds))
                .groupBy(Taxonomies.TAXONOMIES.NAME)
                .orderBy(DSL.count().desc())
                .limit(5)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));

        String highestRatedTitle = readDsl.select(Works.WORKS.TITLE)
                .from(UserWorkProgress.USER_WORK_PROGRESS)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID))
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING.isNotNull()))
                .orderBy(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING.desc(), UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT.desc())
                .limit(1)
                .fetchOneInto(String.class);

        List<String> coverIds = finishedIds.isEmpty()
                ? readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(securityScope.visibleWorksCondition(principal).and(Works.WORKS.BOOK_COVER_PATH.isNotNull()))
                .orderBy(Works.WORKS.ADDED_AT.desc()).limit(6).fetchInto(String.class)
                : readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(Works.WORKS.ID.in(finishedIds).and(Works.WORKS.BOOK_COVER_PATH.isNotNull().or(Works.WORKS.AUDIO_COVER_PATH.isNotNull())))
                .limit(6).fetchInto(String.class);

        int favHour = pa.circadian24h().stream()
                .max(Comparator.comparingInt(HourBucket::minutes))
                .map(HourBucket::hour)
                .orElse(21);

        return new YearInReviewView(
                year,
                principal.displayName() != null ? principal.displayName() : principal.username(),
                pa.booksFinishedYear(),
                pa.totalHoursYear(),
                pa.totalPagesYear(),
                pa.longestStreakDays(),
                pa.avgRating(),
                favHour,
                pa.readingDna().archetype(),
                topAuthors,
                topGenres,
                highestRatedTitle,
                coverIds
        );
    }

    /**
     * Generates a crisp 800x800 PNG Year-in-Review shareable card with zero browser CORS issues.
     * Variants: emerald | editorial | midnight.
     */
    public byte[] renderYearInReviewPng(YolkPrincipal principal, int year, String variant) throws IOException {
        YearInReviewView data = getYearInReview(principal, year);
        String v = variant == null ? "emerald" : variant.trim().toLowerCase(Locale.ROOT);

        Color bgTop, bgBot, cardBg, accent, ink, muted;
        switch (v) {
            case "editorial" -> {
                bgTop = new Color(249, 246, 240);
                bgBot = new Color(238, 231, 220);
                cardBg = new Color(255, 253, 250);
                accent = new Color(180, 83, 44);
                ink = new Color(28, 25, 23);
                muted = new Color(108, 99, 92);
            }
            case "midnight" -> {
                bgTop = new Color(12, 18, 34);
                bgBot = new Color(24, 34, 68);
                cardBg = new Color(30, 41, 72);
                accent = new Color(96, 165, 250);
                ink = new Color(248, 250, 252);
                muted = new Color(148, 163, 184);
            }
            default -> { // emerald
                bgTop = new Color(9, 44, 40);
                bgBot = new Color(17, 74, 64);
                cardBg = new Color(15, 60, 54);
                accent = new Color(234, 197, 118);
                ink = new Color(246, 250, 248);
                muted = new Color(167, 209, 198);
            }
        }

        int size = 800;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);

        g.setPaint(new GradientPaint(0, 0, bgTop, size, size, bgBot));
        g.fillRect(0, 0, size, size);

        // Subtle decorative rings
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 28));
        g.setStroke(new BasicStroke(2f));
        g.drawOval(520, -80, 380, 380);
        g.drawOval(-120, 560, 340, 340);

        // Header
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
        g.setColor(accent);
        g.drawString("YOLK · YEAR IN REVIEW", 52, 68);

        g.setFont(new Font(Font.SERIF, Font.BOLD, 54));
        g.setColor(ink);
        g.drawString(String.valueOf(data.year()), 52, 130);

        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 22));
        g.setColor(muted);
        g.drawString(data.username() + "  ·  " + data.dnaArchetype(), 52, 168);

        // 4 KPI Cards (2x2 grid on left 440px, Cover Mosaic on right 270px)
        drawKpiBox(g, 52, 206, 206, 128, cardBg, accent, ink, muted, String.valueOf(data.booksFinished()), "BOOKS FINISHED");
        drawKpiBox(g, 274, 206, 206, 128, cardBg, accent, ink, muted, data.hoursConsumed() + "h", "TIME CONSUMED");
        drawKpiBox(g, 52, 350, 206, 128, cardBg, accent, ink, muted, String.valueOf(data.pagesRead()), "PAGES READ");
        drawKpiBox(g, 274, 350, 206, 128, cardBg, accent, ink, muted, data.longestStreakDays() + "d", "BEST STREAK");

        // Cover Mosaic (2 columns x 3 rows on right)
        int mx = 508, my = 206, cw = 112, ch = 152, gap = 14;
        for (int i = 0; i < 6; i++) {
            int col = i % 2;
            int row = i / 2;
            int x = mx + col * (cw + gap);
            int y = my + row * (ch + gap);
            g.setColor(cardBg);
            g.fill(new RoundRectangle2D.Double(x, y, cw, ch, 12, 12));
            if (i < data.coverWorkIds().size()) {
                String wid = data.coverWorkIds().get(i);
                Optional<Path> cp = coverStorage.resolveCoverVariant(wid, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.MD)
                        .or(() -> coverStorage.resolveCoverVariant(wid, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.MD));
                if (cp.isPresent()) {
                    try {
                        BufferedImage cover = ImageIO.read(cp.get().toFile());
                        if (cover != null) {
                            g.drawImage(cover, x + 2, y + 2, cw - 4, ch - 4, null);
                        }
                    } catch (IOException ignored) {
                    }
                }
            } else {
                g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 45));
                g.draw(new RoundRectangle2D.Double(x + 1, y + 1, cw - 2, ch - 2, 12, 12));
            }
        }

        // Highlights panel (bottom left)
        g.setColor(cardBg);
        g.fill(new RoundRectangle2D.Double(52, 502, 428, 198, 18, 18));
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 75));
        g.draw(new RoundRectangle2D.Double(52, 502, 428, 198, 18, 18));

        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        g.setColor(accent);
        g.drawString("HIGHLIGHTS", 76, 536);

        String topAuthor = data.topAuthors().isEmpty() ? "—" : data.topAuthors().getFirst().label();
        String topGenre = data.topGenres().isEmpty() ? "—" : data.topGenres().getFirst().label();
        String favBook = data.highestRatedTitle() == null ? "—" : truncate(data.highestRatedTitle(), 32);

        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 18));
        g.setColor(ink);
        g.drawString("Top Author: " + truncate(topAuthor, 26), 76, 576);
        g.drawString("Top Genre:  " + truncate(topGenre, 26), 76, 612);
        g.drawString("Top Rated:  " + favBook, 76, 648);
        g.setColor(muted);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
        g.drawString(String.format("Peak reading hour: %02d:00  ·  Avg rating: %.2f ★", data.favoriteHour(), data.avgRating()), 76, 682);

        // Footer
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        g.setColor(muted);
        g.drawString("Generated locally by Yolk · Self-hosted Reading & Listening", 52, 754);

        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    // =========================================================================
    // 3. Admin Analytics & RFC-4180 CSV Export
    // =========================================================================

    public AdminAnalyticsView getAdminAnalytics(YolkPrincipal principal) {
        requireAdminStats(principal);

        long totalWorks = countLong(readDsl.selectCount().from(Works.WORKS).where(Works.WORKS.DELETED_AT.isNull()).fetchOne(0, Long.class));
        long totalFiles = countLong(readDsl.selectCount().from(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)).fetchOne(0, Long.class));
        long totalBytes = countLong(readDsl.select(DSL.coalesce(DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES), 0L))
                .from(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)).fetchOne(0, Long.class));
        long totalUsers = countLong(readDsl.selectCount().from(eu.pajonti.yolk.jooq.tables.Users.USERS).fetchOne(0, Long.class));

        // 24-month catalog growth
        List<String> addedDates = readDsl.select(Works.WORKS.ADDED_AT)
                .from(Works.WORKS).where(Works.WORKS.DELETED_AT.isNull())
                .fetchInto(String.class);
        YearMonth currentYm = YearMonth.now(ZoneOffset.UTC);
        YearMonth startYm = currentYm.minusMonths(23);
        Map<String, Long> monthAdds = new TreeMap<>();
        for (int i = 0; i < 24; i++) monthAdds.put(startYm.plusMonths(i).toString(), 0L);
        long baselineBefore24m = 0L;
        for (String dt : addedDates) {
            if (dt == null || dt.length() < 7) continue;
            String ym = dt.substring(0, 7);
            if (ym.compareTo(startYm.toString()) < 0) baselineBefore24m++;
            else if (monthAdds.containsKey(ym)) monthAdds.merge(ym, 1L, Long::sum);
        }
        List<GrowthPoint> growth = new ArrayList<>(24);
        long running = baselineBefore24m;
        for (var e : monthAdds.entrySet()) {
            running += e.getValue();
            growth.add(new GrowthPoint(e.getKey(), e.getValue(), running));
        }

        // Storage by format
        List<FormatStorageItem> byFormat = readDsl.select(
                        MediaFiles.MEDIA_FILES.FILE_TYPE,
                        DSL.count(),
                        DSL.coalesce(DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES), java.math.BigDecimal.ZERO))
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .groupBy(MediaFiles.MEDIA_FILES.FILE_TYPE)
                .orderBy(DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES).desc())
                .fetch(r -> new FormatStorageItem(r.value1(), r.value2(), r.value3().longValue()));

        // Storage by library
        List<LibraryStorageItem> byLib = readDsl.select(
                        Libraries.LIBRARIES.ID,
                        Libraries.LIBRARIES.NAME,
                        DSL.countDistinct(Works.WORKS.ID),
                        DSL.coalesce(DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES), java.math.BigDecimal.ZERO))
                .from(Libraries.LIBRARIES)
                .leftJoin(Works.WORKS).on(Works.WORKS.LIBRARY_ID.eq(Libraries.LIBRARIES.ID).and(Works.WORKS.DELETED_AT.isNull()))
                .leftJoin(MediaFiles.MEDIA_FILES).on(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .groupBy(Libraries.LIBRARIES.ID, Libraries.LIBRARIES.NAME)
                .orderBy(Libraries.LIBRARIES.NAME.asc())
                .fetch(r -> new LibraryStorageItem(r.value1(), r.value2(), r.value3(), r.value4().longValue()));

        // Languages
        List<TopCountItem> languages = readDsl.select(DSL.coalesce(Works.WORKS.LANGUAGE, "unknown"), DSL.count())
                .from(Works.WORKS).where(Works.WORKS.DELETED_AT.isNull())
                .groupBy(DSL.coalesce(Works.WORKS.LANGUAGE, "unknown"))
                .orderBy(DSL.count().desc())
                .limit(20)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));

        // Metadata Health Score
        long missCover = countLong(readDsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.BOOK_COVER_PATH.isNull()).and(Works.WORKS.AUDIO_COVER_PATH.isNull()))
                .fetchOne(0, Long.class));
        long missDesc = countLong(readDsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.DESCRIPTION.isNull().or(Works.WORKS.DESCRIPTION.eq(""))))
                .fetchOne(0, Long.class));
        long missAuthor = countLong(readDsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.FTS_AUTHORS_TEXT.eq("")))
                .fetchOne(0, Long.class));
        long missYear = countLong(readDsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.PUBLISHED_YEAR.isNull()))
                .fetchOne(0, Long.class));
        long missIsbn = countLong(readDsl.selectCount().from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull().and(DSL.notExists(
                        DSL.selectOne().from(WorkIdentifiers.WORK_IDENTIFIERS)
                                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(Works.WORKS.ID)
                                        .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("isbn13", "isbn10"))))))
                .fetchOne(0, Long.class));
        double healthScore = totalWorks == 0 ? 100.0 : round1(
                100.0 - (((missCover + missDesc + missIsbn + missAuthor + missYear) * 100.0) / (totalWorks * 5.0))
        );
        MetadataHealthView health = new MetadataHealthView(healthScore, totalWorks, missCover, missDesc, missIsbn, missAuthor, missYear);

        // Conversion Sankey Flows
        var convRows = readDsl.select(ConversionJobs.CONVERSION_JOBS.SOURCE_FORMAT, ConversionJobs.CONVERSION_JOBS.TARGET_FORMAT, ConversionJobs.CONVERSION_JOBS.STATUS)
                .from(ConversionJobs.CONVERSION_JOBS)
                .fetch();
        Map<String, long[]> sankeyMap = new LinkedHashMap<>();
        for (var r : convRows) {
            String key = r.value1() + "->" + r.value2();
            long[] counts = sankeyMap.computeIfAbsent(key, k -> new long[3]);
            counts[0]++;
            if ("COMPLETED".equals(r.value3())) counts[1]++;
            else if ("FAILED".equals(r.value3())) counts[2]++;
        }
        List<SankeyFlowItem> sankey = sankeyMap.entrySet().stream()
                .map(e -> {
                    String[] p = e.getKey().split("->", 2);
                    return new SankeyFlowItem(p[0], p[1], e.getValue()[0], e.getValue()[1], e.getValue()[2]);
                })
                .sorted(Comparator.comparingLong(SankeyFlowItem::totalCount).reversed())
                .toList();

        // Search Success Rate
        long totalSearches = countLong(readDsl.selectCount().from(SearchEvents.SEARCH_EVENTS).fetchOne(0, Long.class));
        long successSearches = countLong(readDsl.selectCount().from(SearchEvents.SEARCH_EVENTS)
                .where(SearchEvents.SEARCH_EVENTS.RESULT_COUNT.gt(0)).fetchOne(0, Long.class));
        long zeroSearches = Math.max(0L, totalSearches - successSearches);
        double searchSuccessPct = totalSearches == 0 ? 100.0 : round1((successSearches * 100.0) / totalSearches);
        List<TopCountItem> topQueries = readDsl.select(SearchEvents.SEARCH_EVENTS.QUERY_TEXT, DSL.count())
                .from(SearchEvents.SEARCH_EVENTS)
                .groupBy(SearchEvents.SEARCH_EVENTS.QUERY_TEXT)
                .orderBy(DSL.count().desc()).limit(10)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));
        List<TopCountItem> topZeroQueries = readDsl.select(SearchEvents.SEARCH_EVENTS.QUERY_TEXT, DSL.count())
                .from(SearchEvents.SEARCH_EVENTS)
                .where(SearchEvents.SEARCH_EVENTS.RESULT_COUNT.eq(0))
                .groupBy(SearchEvents.SEARCH_EVENTS.QUERY_TEXT)
                .orderBy(DSL.count().desc()).limit(10)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));
        SearchSuccessView searchView = new SearchSuccessView(totalSearches, successSearches, zeroSearches, searchSuccessPct, topQueries, topZeroQueries);

        // Access Channels
        long webCount = countLong(readDsl.selectCount().from(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.SOURCE.eq("WEB")).fetchOne(0, Long.class));
        long koboCount = countLong(readDsl.selectCount().from(KoboUserSettings.KOBO_USER_SETTINGS).fetchOne(0, Long.class));
        long koreaderCount = countLong(readDsl.selectCount().from(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq("KOREADER")).fetchOne(0, Long.class));
        long opdsCount = countLong(readDsl.selectCount().from(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq("OPDS")).fetchOne(0, Long.class));
        long komgaCount = countLong(readDsl.selectCount().from(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq("KOMGA")).fetchOne(0, Long.class));
        long absCount = countLong(readDsl.selectCount().from(AbsTokens.ABS_TOKENS).fetchOne(0, Long.class));
        List<ChannelUsageItem> channels = List.of(
                new ChannelUsageItem("WEB", webCount),
                new ChannelUsageItem("KOBO", koboCount),
                new ChannelUsageItem("KOREADER", koreaderCount),
                new ChannelUsageItem("OPDS", opdsCount),
                new ChannelUsageItem("KOMGA", komgaCount),
                new ChannelUsageItem("ABS", absCount)
        );

        // Security Signals (last 30d LOGIN_FAILED / LOGIN_SUCCESS / GeoIP)
        String cutoff30d = Instant.now().minus(30, ChronoUnit.DAYS).toString();
        long loginOk = countLong(readDsl.selectCount().from(AuditLogs.AUDIT_LOGS)
                .where(AuditLogs.AUDIT_LOGS.ACTION.eq("LOGIN_SUCCESS").and(AuditLogs.AUDIT_LOGS.TIMESTAMP.ge(cutoff30d)))
                .fetchOne(0, Long.class));
        long loginFail = countLong(readDsl.selectCount().from(AuditLogs.AUDIT_LOGS)
                .where(AuditLogs.AUDIT_LOGS.ACTION.eq("LOGIN_FAILED").and(AuditLogs.AUDIT_LOGS.TIMESTAMP.ge(cutoff30d)))
                .fetchOne(0, Long.class));
        List<TopCountItem> failedIps = readDsl.select(DSL.coalesce(AuditLogs.AUDIT_LOGS.IP_ADDRESS, "unknown"), DSL.count())
                .from(AuditLogs.AUDIT_LOGS)
                .where(AuditLogs.AUDIT_LOGS.ACTION.eq("LOGIN_FAILED").and(AuditLogs.AUDIT_LOGS.TIMESTAMP.ge(cutoff30d)))
                .groupBy(AuditLogs.AUDIT_LOGS.IP_ADDRESS)
                .orderBy(DSL.count().desc()).limit(10)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));
        List<TopCountItem> topCountries = readDsl.select(AuditLogs.AUDIT_LOGS.COUNTRY_CODE, DSL.count())
                .from(AuditLogs.AUDIT_LOGS)
                .where(AuditLogs.AUDIT_LOGS.COUNTRY_CODE.isNotNull().and(AuditLogs.AUDIT_LOGS.COUNTRY_CODE.ne("")))
                .groupBy(AuditLogs.AUDIT_LOGS.COUNTRY_CODE)
                .orderBy(DSL.count().desc()).limit(10)
                .fetch(r -> new TopCountItem(r.value1(), r.value2()));

        return new AdminAnalyticsView(
                totalWorks, totalFiles, totalBytes, totalUsers,
                growth, byFormat, byLib, languages, health, sankey, searchView, channels,
                new SecurityAnalyticsView(loginOk, loginFail, failedIps, topCountries)
        );
    }

    public String exportAdminCsv(YolkPrincipal principal) {
        AdminAnalyticsView data = getAdminAnalytics(principal);
        StringBuilder sb = new StringBuilder();
        sb.append("section,key,metric_1,metric_2\n");
        sb.append("summary,total_works,").append(data.totalWorks()).append(",\n");
        sb.append("summary,total_files,").append(data.totalFiles()).append(",\n");
        sb.append("summary,total_storage_bytes,").append(data.totalStorageBytes()).append(",\n");
        sb.append("summary,metadata_health_percent,").append(data.metadataHealth().overallScorePercent()).append(",\n");
        sb.append("summary,search_success_rate_percent,").append(data.searchSuccess().successRatePercent()).append(",\n");
        for (var f : data.storageByFormat()) {
            sb.append("format,").append(csvEscape(f.format())).append(',').append(f.fileCount()).append(',').append(f.totalBytes()).append('\n');
        }
        for (var l : data.storageByLibrary()) {
            sb.append("library,").append(csvEscape(l.libraryName())).append(',').append(l.workCount()).append(',').append(l.totalBytes()).append('\n');
        }
        for (var s : data.conversionSankey()) {
            sb.append("conversion,").append(csvEscape(s.sourceFormat() + "->" + s.targetFormat())).append(',').append(s.completedCount()).append(',').append(s.failedCount()).append('\n');
        }
        for (var ch : data.accessChannels()) {
            sb.append("channel,").append(csvEscape(ch.channel())).append(',').append(ch.activeCount()).append(",\n");
        }
        return sb.toString();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private ReadingGoalView buildGoalView(String userId, int year, int actualBooks, double actualHours, int actualPages) {
        return buildGoalViewOn(readDsl, userId, year, actualBooks, actualHours, actualPages);
    }

    private ReadingGoalView buildGoalViewOn(DSLContext dsl, String userId, int year, int actualBooks, double actualHours, int actualPages) {
        ReadingGoalsRecord rec = dsl.selectFrom(ReadingGoals.READING_GOALS)
                .where(ReadingGoals.READING_GOALS.USER_ID.eq(userId).and(ReadingGoals.READING_GOALS.YEAR.eq(year)))
                .fetchOne();
        int targetBooks = rec != null && rec.getTargetBooks() != null ? rec.getTargetBooks() : 0;
        double targetHours = rec != null && rec.getTargetHours() != null ? rec.getTargetHours() : 0.0;
        int targetPages = rec != null && rec.getTargetPages() != null ? rec.getTargetPages() : 0;

        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        double yearRatio = today.getYear() > year ? 1.0 : (today.getYear() < year ? 0.0 : (double) today.getDayOfYear() / today.lengthOfYear());
        double expected = round1(targetBooks * yearRatio);
        double delta = round1(actualBooks - expected);
        String pace = targetBooks == 0 ? "ON_TRACK" : (delta >= 0.5 ? "AHEAD" : (delta <= -1.0 ? "BEHIND" : "ON_TRACK"));
        return new ReadingGoalView(year, targetBooks, targetHours, targetPages, actualBooks, actualHours, actualPages, expected, delta, pace);
    }

    /**
     * Reading DNA Series Order Score (0..100):
     * Measures how faithfully the user finishes series books in ascending series position order.
     */
    private int computeSeriesOrderScore(String userId) {
        var rows = readDsl.select(
                        WorkSeries.WORK_SERIES.SERIES_ID,
                        WorkSeries.WORK_SERIES.POSITION_NUM,
                        DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT))
                .from(UserWorkProgress.USER_WORK_PROGRESS)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID))
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.eq("READ"))
                        .and(WorkSeries.WORK_SERIES.POSITION_NUM.isNotNull()))
                .fetch();

        record ReadPos(double pos, String finishedAt) {}
        Map<String, List<ReadPos>> bySeries = new HashMap<>();
        for (var r : rows) {
            bySeries.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(new ReadPos(r.value2(), r.value3() == null ? "" : r.value3()));
        }

        int totalPairs = 0;
        int concordantPairs = 0;
        for (List<ReadPos> list : bySeries.values()) {
            if (list.size() < 2) continue;
            list.sort(Comparator.comparing(ReadPos::finishedAt));
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    totalPairs++;
                    if (list.get(i).pos() <= list.get(j).pos()) {
                        concordantPairs++;
                    }
                }
            }
        }
        return totalPairs == 0 ? 100 : clamp100((int) Math.round((concordantPairs * 100.0) / totalPairs));
    }

    private List<SeriesProgressItem> computeSeriesProgress(String userId) {
        var rows = readDsl.select(
                        Series.SERIES.ID,
                        Series.SERIES.TITLE,
                        DSL.countDistinct(WorkSeries.WORK_SERIES.WORK_ID),
                        DSL.countDistinct(DSL.when(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.eq("READ"), WorkSeries.WORK_SERIES.WORK_ID)))
                .from(Series.SERIES)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID).and(Works.WORKS.DELETED_AT.isNull()))
                .leftJoin(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(WorkSeries.WORK_SERIES.WORK_ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)))
                .groupBy(Series.SERIES.ID, Series.SERIES.TITLE)
                .orderBy(DSL.countDistinct(WorkSeries.WORK_SERIES.WORK_ID).desc())
                .limit(12)
                .fetch();
        List<SeriesProgressItem> out = new ArrayList<>();
        for (var r : rows) {
            int total = r.value3();
            int read = r.value4();
            double pct = total == 0 ? 0.0 : round1((read * 100.0) / total);
            out.add(new SeriesProgressItem(r.value1(), r.value2(), total, read, pct));
        }
        return out;
    }

    private int[] computeStreaks(Set<String> activeDates, LocalDate today) {
        if (activeDates.isEmpty()) return new int[]{0, 0};
        List<LocalDate> sorted = activeDates.stream()
                .map(s -> {
                    try {
                        return LocalDate.parse(s);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .filter(d -> d != null)
                .distinct()
                .sorted()
                .toList();
        if (sorted.isEmpty()) return new int[]{0, 0};

        int longest = 1, cur = 1;
        for (int i = 1; i < sorted.size(); i++) {
            if (ChronoUnit.DAYS.between(sorted.get(i - 1), sorted.get(i)) == 1) {
                cur++;
                longest = Math.max(longest, cur);
            } else {
                cur = 1;
            }
        }
        int current = 0;
        LocalDate cursor = activeDates.contains(today.toString()) ? today : today.minusDays(1);
        while (activeDates.contains(cursor.toString())) {
            current++;
            cursor = cursor.minusDays(1);
        }
        return new int[]{current, longest};
    }

    private String computeArchetype(int pace, int consistency, int genre, int audio, int nightOwl, int seriesOrder, int deepReader) {
        if (audio >= 60) return "Audio Explorer";
        if (nightOwl >= 55) return "Midnight Bibliophile";
        if (seriesOrder >= 90 && pace >= 50) return "Series Architect";
        if (genre >= 70) return "Eclectic Polymath";
        if (deepReader >= 70) return "Deep Annotator";
        if (consistency >= 65) return "Steady Ritualist";
        return "Curated Reader";
    }

    private void drawKpiBox(Graphics2D g, int x, int y, int w, int h, Color bg, Color accent, Color ink, Color muted, String value, String label) {
        g.setColor(bg);
        g.fill(new RoundRectangle2D.Double(x, y, w, h, 18, 18));
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 75));
        g.draw(new RoundRectangle2D.Double(x, y, w, h, 18, 18));
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 38));
        g.setColor(ink);
        g.drawString(value, x + 22, y + 66);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        g.setColor(muted);
        g.drawString(label, x + 22, y + 102);
    }

    private int extractMonthIndex(String isoDate) {
        if (isoDate == null || isoDate.length() < 7) return -1;
        try {
            return Integer.parseInt(isoDate.substring(5, 7)) - 1;
        } catch (Exception e) {
            return -1;
        }
    }

    private int extractHourUtc(String isoTimestamp) {
        if (isoTimestamp == null) return 20;
        try {
            return OffsetDateTime.parse(isoTimestamp).withOffsetSameInstant(ZoneOffset.UTC).getHour();
        } catch (Exception e) {
            try {
                return Instant.parse(isoTimestamp).atZone(ZoneOffset.UTC).getHour();
            } catch (Exception ignored) {
                return 20;
            }
        }
    }

    private String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max - 1) + "…");
    }

    private String csvEscape(String raw) {
        if (raw == null) return "";
        if (raw.contains(",") || raw.contains("\"") || raw.contains("\n")) {
            return "\"" + raw.replace("\"", "\"\"") + "\"";
        }
        return raw;
    }

    private long countLong(Long v) {
        return v == null ? 0L : v;
    }

    private int clamp100(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private void requireOwnStats(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_VIEW_OWN_STATS) && !principal.isAdmin())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_VIEW_OWN_STATS permission");
        }
    }

    private void requireAdminStats(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_VIEW_LIBRARY_STATS) && !principal.isAdmin())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_VIEW_LIBRARY_STATS permission");
        }
    }
}
