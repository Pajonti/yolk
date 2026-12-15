package eu.pajonti.yolk.shelves;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.UserHiddenSeries;
import eu.pajonti.yolk.jooq.tables.UserSettings;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Modular user-configurable dashboard returning horizontal discovery rails (REQ-07-01).
 */
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {

    private static final String LAYOUT_SETTING_KEY = "dashboard.rails";
    private static final List<String> DEFAULT_RAILS = List.of(
            "continueReading", "continueSeries", "recentlyAdded", "recentlyFinished", "randomDiscovery"
    );

    public record DashboardRail(String id, String titleKey, List<CatalogService.WorkCardView> items) {}
    public record DashboardLayoutRequest(List<String> rails) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final CatalogSecurityScope securityScope;
    private final CatalogService catalogService;
    private final ObjectMapper objectMapper;

    public DashboardController(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            CatalogSecurityScope securityScope,
            CatalogService catalogService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.securityScope = securityScope;
        this.catalogService = catalogService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public Map<String, Object> getDashboard() {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        List<String> enabledRails = loadLayout(principal.userId());
        Condition visible = securityScope.visibleWorksCondition(principal);

        List<DashboardRail> rails = new ArrayList<>();
        for (String railId : enabledRails) {
            List<CatalogService.WorkCardView> items = switch (railId) {
                case "continueReading" -> fetchContinueReading(principal, visible);
                case "continueSeries" -> fetchContinueSeries(principal, visible);
                case "recentlyAdded" -> fetchRecentlyAdded(principal, visible);
                case "recentlyFinished" -> fetchRecentlyFinished(principal, visible);
                case "randomDiscovery" -> fetchRandomDiscovery(principal, visible);
                default -> List.of();
            };
            rails.add(new DashboardRail(railId, "dashboard.rails." + railId, items));
        }

        Long totalWorks = readDsl.selectCount().from(Works.WORKS).where(visible).fetchOne(0, Long.class);
        return Map.of(
                "layout", enabledRails,
                "totalWorks", totalWorks == null ? 0L : totalWorks,
                "rails", rails
        );
    }

    @PutMapping("/layout")
    public Map<String, Object> saveLayout(@RequestBody DashboardLayoutRequest req) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        List<String> rails = (req.rails() == null || req.rails().isEmpty()) ? DEFAULT_RAILS : req.rails();
        String json;
        try {
            json = objectMapper.writeValueAsString(rails);
        } catch (Exception e) {
            json = "[]";
        }
        String now = Instant.now().toString();
        writeDsl.insertInto(UserSettings.USER_SETTINGS)
                .set(UserSettings.USER_SETTINGS.USER_ID, principal.userId())
                .set(UserSettings.USER_SETTINGS.SETTING_KEY, LAYOUT_SETTING_KEY)
                .set(UserSettings.USER_SETTINGS.SETTING_VALUE, json)
                .set(UserSettings.USER_SETTINGS.UPDATED_AT, now)
                .onConflict(UserSettings.USER_SETTINGS.USER_ID, UserSettings.USER_SETTINGS.SETTING_KEY)
                .doUpdate()
                .set(UserSettings.USER_SETTINGS.SETTING_VALUE, json)
                .set(UserSettings.USER_SETTINGS.UPDATED_AT, now)
                .execute();
        return Map.of("layout", rails);
    }

    private List<CatalogService.WorkCardView> fetchContinueReading(YolkPrincipal p, Condition visible) {
        List<WorksRecord> rows = readDsl.select(Works.WORKS.fields())
                .from(Works.WORKS)
                .join(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(p.userId())))
                .where(visible
                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.in("READING", "RE_READING", "PARTIALLY_READ"))
                        .and(UserWorkProgress.USER_WORK_PROGRESS.HIDE_FROM_CONTINUE.eq(0))
                        .and(UserWorkProgress.USER_WORK_PROGRESS.IS_ARCHIVED.eq(0)))
                .orderBy(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT.desc().nullsLast())
                .limit(12)
                .fetchInto(WorksRecord.class);
        return catalogService.toCardViews(rows, p.userId());
    }

    private List<CatalogService.WorkCardView> fetchContinueSeries(YolkPrincipal p, Condition visible) {
        Set<String> hiddenSeries = readDsl.select(UserHiddenSeries.USER_HIDDEN_SERIES.SERIES_ID)
                .from(UserHiddenSeries.USER_HIDDEN_SERIES)
                .where(UserHiddenSeries.USER_HIDDEN_SERIES.USER_ID.eq(p.userId()))
                .fetchSet(UserHiddenSeries.USER_HIDDEN_SERIES.SERIES_ID);

        var rows = readDsl.select(WorkSeries.WORK_SERIES.SERIES_ID, Works.WORKS.ID, org.jooq.impl.DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNSET"))
                .from(WorkSeries.WORK_SERIES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .leftJoin(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(p.userId())))
                .where(visible)
                .orderBy(WorkSeries.WORK_SERIES.SERIES_ID.asc(), WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast())
                .fetch();

        Map<String, List<org.jooq.Record3<String, String, String>>> bySeries = new LinkedHashMap<>();
        for (var r : rows) {
            if (!hiddenSeries.contains(r.value1())) {
                bySeries.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r);
            }
        }
        List<String> nextIds = new ArrayList<>();
        for (var list : bySeries.values()) {
            boolean hasRead = list.stream().anyMatch(r -> "READ".equals(r.value3()));
            if (!hasRead) continue;
            list.stream().filter(r -> !"READ".equals(r.value3())).findFirst().ifPresent(r -> nextIds.add(r.value2()));
        }
        if (nextIds.isEmpty()) return List.of();
        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.in(nextIds)).limit(12).fetch();
        return catalogService.toCardViews(works, p.userId());
    }

    private List<CatalogService.WorkCardView> fetchRecentlyAdded(YolkPrincipal p, Condition visible) {
        List<WorksRecord> rows = readDsl.selectFrom(Works.WORKS)
                .where(visible)
                .orderBy(Works.WORKS.ADDED_AT.desc(), Works.WORKS.ID.desc())
                .limit(12)
                .fetch();
        return catalogService.toCardViews(rows, p.userId());
    }

    private List<CatalogService.WorkCardView> fetchRecentlyFinished(YolkPrincipal p, Condition visible) {
        List<WorksRecord> rows = readDsl.select(Works.WORKS.fields())
                .from(Works.WORKS)
                .join(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(p.userId())))
                .where(visible.and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.eq("READ")))
                .orderBy(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED.desc().nullsLast())
                .limit(12)
                .fetchInto(WorksRecord.class);
        return catalogService.toCardViews(rows, p.userId());
    }

    private List<CatalogService.WorkCardView> fetchRandomDiscovery(YolkPrincipal p, Condition visible) {
        var page = catalogService.queryWorks(p, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                "UNSET", null, null, null, "random", "asc", String.valueOf(java.time.LocalDate.now().getDayOfYear()), null, 10
        ));
        return page.items();
    }

    private List<String> loadLayout(String userId) {
        String raw = readDsl.select(UserSettings.USER_SETTINGS.SETTING_VALUE)
                .from(UserSettings.USER_SETTINGS)
                .where(UserSettings.USER_SETTINGS.USER_ID.eq(userId)
                        .and(UserSettings.USER_SETTINGS.SETTING_KEY.eq(LAYOUT_SETTING_KEY)))
                .fetchOne(0, String.class);
        if (raw == null || raw.isBlank()) return DEFAULT_RAILS;
        try {
            List<String> parsed = objectMapper.readValue(raw, new TypeReference<>() {});
            return parsed.isEmpty() ? DEFAULT_RAILS : parsed;
        } catch (Exception e) {
            return DEFAULT_RAILS;
        }
    }
}
