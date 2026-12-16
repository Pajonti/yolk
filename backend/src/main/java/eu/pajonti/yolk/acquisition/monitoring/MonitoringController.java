package eu.pajonti.yolk.acquisition.monitoring;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/acquisition")
@Tag(name = "Acquisition Monitoring", description = "Author/Series monitoring, 1-click fill series, holds, calendar, import lists and discover")
public class MonitoringController {

    private final MonitoringService monitoringService;

    public MonitoringController(MonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    public record DismissInput(String targetType, String targetKey) {}
    public record AddExclusionInput(String provider, String foreignId, String title, String authorName) {}

    @PutMapping("/authors/{contributorId}/monitoring")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Configure author monitoring (all/future/latest/none/series)")
    public MonitoringService.AuthorMonitoringView updateAuthorMonitoring(
            @PathVariable String contributorId,
            @RequestBody MonitoringService.AuthorMonitoringInput input
    ) {
        return monitoringService.updateAuthorMonitoring(contributorId, input);
    }

    @PutMapping("/works/{workId}/monitoring")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Toggle work monitored/excluded flags")
    public Map<String, Object> updateWorkMonitoring(
            @PathVariable String workId,
            @RequestBody MonitoringService.WorkMonitoringInput input
    ) {
        return monitoringService.updateWorkMonitoring(workId, input);
    }

    @PutMapping("/series/{seriesId}/monitoring")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Configure series monitoring (UPCOMING/ALL)")
    public Map<String, Object> updateSeriesMonitoring(
            @PathVariable String seriesId,
            @RequestBody MonitoringService.SeriesMonitoringInput input
    ) {
        return monitoringService.updateSeriesMonitoring(seriesId, input);
    }

    @PostMapping("/series/{seriesId}/fill")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "1-click Fill Series: mark all unowned non-excluded volumes WANTED")
    public MonitoringService.SeriesFillResult fillSeries(@PathVariable String seriesId) {
        return monitoringService.fillSeries(seriesId);
    }

    @GetMapping("/calendar")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List past and upcoming monitored/wanted releases for the calendar view")
    public List<MonitoringService.CalendarItem> calendar(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to
    ) {
        return monitoringService.getCalendar(from, to);
    }

    @GetMapping("/holds")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List active future-release search holds")
    public List<MonitoringService.SearchHoldView> holds() {
        return monitoringService.listHolds();
    }

    @DeleteMapping("/holds/{workId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Release a search hold manually")
    public void removeHold(@PathVariable String workId) {
        monitoringService.removeHold(workId);
    }

    @PostMapping("/tasks/author-discovery")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Run monitored author discovery and create future-release holds")
    public MonitoringService.AuthorDiscoverySummary runAuthorDiscovery() {
        return monitoringService.runAuthorDiscovery();
    }

    @PostMapping("/tasks/search-wanted")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Run automated wanted search (respecting acquisition.auto_grab_enabled)")
    public Map<String, Integer> runSearchWanted() {
        return monitoringService.runSearchWanted();
    }

    @GetMapping("/import-lists")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List configured import lists")
    public List<MonitoringService.ImportListView> listImportLists() {
        return monitoringService.listImportLists();
    }

    @PostMapping("/import-lists")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create an import list")
    public MonitoringService.ImportListView createImportList(@RequestBody MonitoringService.UpsertImportListInput input) {
        return monitoringService.createImportList(input);
    }

    @DeleteMapping("/import-lists/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete an import list")
    public void deleteImportList(@PathVariable String id) {
        monitoringService.deleteImportList(id);
    }

    @PostMapping("/import-lists/{id}/sync")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Sync an import list respecting exclusions")
    public Map<String, Object> syncImportList(@PathVariable String id) {
        return monitoringService.syncImportList(id);
    }

    @GetMapping("/import-lists/exclusions")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List import list exclusions")
    public List<MonitoringService.ImportListExclusionView> listExclusions() {
        return monitoringService.listExclusions();
    }

    @PostMapping("/import-lists/exclusions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Add an import list exclusion")
    public MonitoringService.ImportListExclusionView addExclusion(@RequestBody AddExclusionInput input) {
        return monitoringService.addExclusion(input.provider(), input.foreignId(), input.title(), input.authorName());
    }

    @DeleteMapping("/import-lists/exclusions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Remove an import list exclusion")
    public void deleteExclusion(@PathVariable String id) {
        monitoringService.deleteExclusion(id);
    }

    @GetMapping("/discover")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List personalized recommendations filtered by user dismissals")
    public List<MonitoringService.RecommendationView> discover() {
        String userId = AuthContext.current().map(p -> p.userId()).orElse(null);
        return monitoringService.listDiscover(userId);
    }

    @PostMapping("/discover/dismiss")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Dismiss a book or author from Discover recommendations")
    public void dismiss(@RequestBody DismissInput input) {
        String userId = AuthContext.current().map(p -> p.userId()).orElseThrow();
        monitoringService.dismissRecommendation(userId, input.targetType(), input.targetKey());
    }
}
