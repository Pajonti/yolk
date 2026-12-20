package eu.pajonti.yolk.analytics;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@RestController
@RequestMapping("/api/v1/analytics")
@Tag(name = "Analytics", description = "Personal Reading DNA, 52w Heatmaps, Goals, 800x800 Year-in-Review PNG & Admin Sankey/Search/CSV")
public class AnalyticsController {

    private final AnalyticsService analyticsService;

    public AnalyticsController(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @GetMapping("/personal")
    @Operation(summary = "Compute personal reading & listening analytics, 52w heatmap, 24h clock, drop-off, funnel & 8-axis Reading DNA")
    public AnalyticsService.PersonalAnalyticsView personal(@RequestParam(required = false) Integer year) {
        return analyticsService.getPersonalAnalytics(AuthContext.requireAuthenticated(), year);
    }

    @GetMapping("/goals/{year}")
    @Operation(summary = "Get user annual reading goal and current pace delta (ahead/behind)")
    public AnalyticsService.ReadingGoalView getGoal(@PathVariable int year) {
        return analyticsService.getGoal(AuthContext.requireAuthenticated(), year);
    }

    @PutMapping("/goals/{year}")
    @Operation(summary = "Create or update user annual reading goal (target books, hours, pages)")
    public AnalyticsService.ReadingGoalView upsertGoal(
            @PathVariable int year,
            @RequestBody AnalyticsService.UpsertReadingGoalRequest req
    ) {
        return analyticsService.upsertGoal(AuthContext.requireAuthenticated(), year, req);
    }

    @GetMapping("/year-in-review/{year}")
    @Operation(summary = "Get structured Year-in-Review summary for a given year")
    public AnalyticsService.YearInReviewView yearInReview(@PathVariable int year) {
        return analyticsService.getYearInReview(AuthContext.requireAuthenticated(), year);
    }

    @GetMapping(value = "/year-in-review/{year}/card.png", produces = MediaType.IMAGE_PNG_VALUE)
    @Operation(summary = "Render shareable 800x800 PNG Year-in-Review card (emerald | editorial | midnight) with server-side cover mosaic")
    public ResponseEntity<byte[]> yearInReviewPng(
            @PathVariable int year,
            @RequestParam(defaultValue = "emerald") String variant
    ) throws IOException {
        byte[] png = analyticsService.renderYearInReviewPng(AuthContext.requireAuthenticated(), year, variant);
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"yolk-year-in-review-" + year + "-" + variant + ".png\"")
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                .body(png);
    }

    @GetMapping("/admin")
    @Operation(summary = "Get admin library analytics: 24m growth, storage, metadata health, conversion Sankey, search success & channels")
    public AnalyticsService.AdminAnalyticsView admin() {
        return analyticsService.getAdminAnalytics(AuthContext.requireAuthenticated());
    }

    @GetMapping(value = "/admin/export.csv", produces = "text/csv")
    @Operation(summary = "Export admin library & conversion analytics as RFC-4180 UTF-8 CSV")
    public ResponseEntity<byte[]> exportAdminCsv() {
        String csv = analyticsService.exportAdminCsv(AuthContext.requireAuthenticated());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk-analytics.csv\"")
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
