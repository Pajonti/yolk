package eu.pajonti.yolk.acquisition.pipeline;

import eu.pajonti.yolk.acquisition.clients.DownloadClientAdapter;
import eu.pajonti.yolk.acquisition.clients.DownloadClientService;
import eu.pajonti.yolk.acquisition.search.ReleaseCandidate;
import eu.pajonti.yolk.acquisition.search.ReleaseDecisionEngine;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/acquisition")
@Tag(name = "Acquisition Pipeline", description = "Interactive search, grabbing, 11-state download queue, blocklist and history")
public class AcquisitionController {

    private final ReleaseDecisionEngine decisionEngine;
    private final DownloadImportService importService;
    private final DownloadMonitorService monitorService;
    private final DownloadClientService clientService;

    public AcquisitionController(
            ReleaseDecisionEngine decisionEngine,
            DownloadImportService importService,
            DownloadMonitorService monitorService,
            DownloadClientService clientService
    ) {
        this.decisionEngine = decisionEngine;
        this.importService = importService;
        this.monitorService = monitorService;
        this.clientService = clientService;
    }

    public record RejectInput(String reason) {}

    @PostMapping("/works/{workId}/search")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Run interactive search across indexers with transparent scoring and rejection reasons")
    public ReleaseCandidate.InteractiveSearchResult interactiveSearch(
            @PathVariable String workId,
            @RequestParam(defaultValue = "EBOOK") String mediaSlot
    ) {
        return decisionEngine.searchWork(workId, mediaSlot, false);
    }

    @GetMapping("/search/last-debug")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Inspect the last search cascade & per-indexer debug trace")
    public ReleaseCandidate.SearchDebugTrace lastDebug(@RequestParam(required = false) String workId) {
        return decisionEngine.getLastDebugTrace(workId);
    }

    @PostMapping("/slskd/search")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Run strictly interactive slskd Soulseek search")
    public List<DownloadClientAdapter.SlskdSearchResult> slskdSearch(
            @RequestParam(required = false) String clientId,
            @RequestParam String query
    ) {
        return clientService.interactiveSlskdSearch(clientId, query);
    }

    @PostMapping("/grab")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Grab a release (manual or automatic, respecting DelayProfiles)")
    public DownloadImportService.GrabOutcome grab(@RequestBody DownloadImportService.GrabInput input) {
        return importService.grabRelease(input);
    }

    @GetMapping("/downloads")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List active and recent 11-state downloads")
    public List<DownloadImportService.DownloadView> listDownloads(
            @RequestParam(required = false) String state,
            @RequestParam(defaultValue = "100") int limit
    ) {
        return importService.listDownloads(state, limit);
    }

    @PostMapping("/downloads/poll")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Trigger an immediate poll of all active downloads and pending releases")
    public Map<String, Integer> pollNow() {
        int polled = monitorService.pollActiveDownloads();
        int promoted = monitorService.promoteDuePendingReleases();
        int released = monitorService.releaseExpiredPairHolds();
        return Map.of("polled", polled, "promoted", promoted, "released", released);
    }

    @PostMapping("/downloads/{id}/import")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Trigger or retry post-download validation and placement (can also force-release IMPORT_HELD)")
    public Map<String, String> triggerImport(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean forceReleaseHold
    ) {
        var rec = importService.importDownload(id, forceReleaseHold);
        return Map.of("id", rec.getId(), "state", rec.getState());
    }

    @PostMapping("/downloads/{id}/reject")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "1-click Reject Import: remove imported library file, blocklist release, restore WANTED")
    public void rejectImport(@PathVariable String id, @RequestBody(required = false) RejectInput input) {
        importService.rejectImport(id, input == null ? null : input.reason());
    }

    @GetMapping("/pending-releases")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List releases waiting on DelayProfile or freeleech window")
    public List<DownloadImportService.PendingReleaseView> listPending() {
        return importService.listPendingReleases();
    }

    @PostMapping("/pending-releases/{id}/grab")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Bypass delay timer and grab a pending release immediately")
    public Map<String, String> promotePending(@PathVariable String id) {
        var rec = importService.promotePendingRelease(id);
        return Map.of("downloadId", rec.getId(), "state", rec.getState());
    }

    @DeleteMapping("/pending-releases/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Cancel and delete a pending release")
    public void deletePending(@PathVariable String id) {
        importService.deletePendingRelease(id);
    }

    @GetMapping("/blocklist")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List blocklisted releases and book-scoped language blocks")
    public List<DownloadImportService.BlocklistView> listBlocklist(@RequestParam(defaultValue = "100") int limit) {
        return importService.listBlocklist(limit);
    }

    @DeleteMapping("/blocklist/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Remove an entry from the blocklist")
    public void deleteBlocklist(@PathVariable String id) {
        importService.deleteBlocklistEntry(id);
    }

    @GetMapping("/history")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List immutable acquisition history events")
    public List<DownloadImportService.HistoryView> listHistory(
            @RequestParam(required = false) String workId,
            @RequestParam(defaultValue = "100") int limit
    ) {
        return importService.listHistory(workId, limit);
    }
}
