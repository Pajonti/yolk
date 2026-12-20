package eu.pajonti.yolk.protocols.hardcover;

import eu.pajonti.yolk.security.YolkPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Hardcover.app GraphQL Sync & Auto-Fetch Match Queue controller (/api/v1/hardcover/**).
 */
@RestController
@RequestMapping("/api/v1/hardcover")
public class HardcoverSyncController {

    private final HardcoverSyncService hardcoverService;

    public HardcoverSyncController(HardcoverSyncService hardcoverService) {
        this.hardcoverService = hardcoverService;
    }

    @GetMapping("/settings")
    public HardcoverSyncService.HardcoverSettingsView getSettings(@AuthenticationPrincipal YolkPrincipal principal) {
        return hardcoverService.getSettings(principal);
    }

    @PutMapping("/settings")
    public HardcoverSyncService.HardcoverSettingsView updateSettings(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody HardcoverSyncService.UpdateHardcoverSettingsInput input
    ) {
        return hardcoverService.updateSettings(principal, input);
    }

    @GetMapping("/works/{workId}/blacklist")
    public HardcoverSyncService.WorkBlacklistView getBlacklist(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        return hardcoverService.getWorkBlacklist(principal, workId);
    }

    @PutMapping("/works/{workId}/blacklist")
    public HardcoverSyncService.WorkBlacklistView updateBlacklist(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId,
            @RequestBody HardcoverSyncService.WorkBlacklistInput input
    ) {
        return hardcoverService.updateWorkBlacklist(principal, workId, input);
    }

    @PostMapping("/sync/{workId}")
    public HardcoverSyncService.SyncWorkResult syncWork(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        return hardcoverService.syncWork(principal, workId);
    }

    @PostMapping("/auto-fetch")
    public List<HardcoverSyncService.MatchCandidateView> autoFetch(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "10") int limit
    ) {
        return hardcoverService.runAutoFetchIds(principal, limit);
    }

    @GetMapping("/matches")
    public List<HardcoverSyncService.MatchCandidateView> listMatches(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(required = false) String status
    ) {
        return hardcoverService.listMatches(principal, status);
    }

    @PostMapping("/matches/{matchId}/approve")
    public HardcoverSyncService.MatchCandidateView approve(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String matchId
    ) {
        return hardcoverService.reviewMatch(principal, matchId, true);
    }

    @PostMapping("/matches/{matchId}/reject")
    public HardcoverSyncService.MatchCandidateView reject(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String matchId
    ) {
        return hardcoverService.reviewMatch(principal, matchId, false);
    }
}
