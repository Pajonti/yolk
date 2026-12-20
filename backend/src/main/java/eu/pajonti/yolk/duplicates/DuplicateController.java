package eu.pajonti.yolk.duplicates;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/duplicates")
@Tag(name = "Duplicates", description = "5-signal Union-Find duplicate detection, 6 resolution strategies & Attach/Detach MediaFiles")
public class DuplicateController {

    public record DismissRequest(List<String> workIds, String reason) {}

    private final DuplicateDetectionService detectionService;
    private final DuplicateResolutionService resolutionService;

    public DuplicateController(
            DuplicateDetectionService detectionService,
            DuplicateResolutionService resolutionService
    ) {
        this.detectionService = detectionService;
        this.resolutionService = resolutionService;
    }

    @PostMapping("/scan")
    @Operation(summary = "Rebuild incremental 5-signal duplicate index (ISBN, EXTERNAL_ID, TITLE_AUTHOR, SAME_FOLDER, FILENAME)")
    public DuplicateDetectionService.ScanSummary scan(@RequestParam(required = false) String libraryId) {
        return detectionService.rebuildIndex(AuthContext.requireAuthenticated(), libraryId);
    }

    @GetMapping
    @Operation(summary = "List detected Union-Find duplicate work groups (excluding user-dismissed pairs by default)")
    public List<DuplicateDetectionService.DuplicateGroupView> listGroups(
            @RequestParam(required = false) String libraryId,
            @RequestParam(required = false) String signal,
            @RequestParam(defaultValue = "false") boolean includeDismissed
    ) {
        return detectionService.listGroups(AuthContext.requireAuthenticated(), libraryId, signal, includeDismissed);
    }

    @PostMapping("/dismiss")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Dismiss a duplicate group/pair for the current user")
    public void dismiss(@RequestBody DismissRequest req) {
        detectionService.dismissGroup(AuthContext.requireAuthenticated(), req.workIds(), req.reason());
    }

    @DeleteMapping("/dismiss")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Restore a previously dismissed duplicate pair for the current user")
    public void undismiss(@RequestParam String workIdA, @RequestParam String workIdB) {
        detectionService.undismissPair(AuthContext.requireAuthenticated(), workIdA, workIdB);
    }

    @PostMapping("/resolve/preview")
    @Operation(summary = "Preview (dry-run) duplicate resolution plan across any of the 6 strategies")
    public DuplicateResolutionService.ResolutionPreview previewResolve(
            @RequestBody DuplicateResolutionService.ResolveRequest req
    ) {
        return resolutionService.preview(AuthContext.requireAuthenticated(), req);
    }

    @PostMapping("/resolve")
    @Operation(summary = "Execute duplicate resolution with free disk space check, automatic backup & pipeline job cancellation")
    public DuplicateResolutionService.ResolutionResult executeResolve(
            @RequestBody DuplicateResolutionService.ResolveRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return resolutionService.execute(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @GetMapping("/history")
    @Operation(summary = "List recent duplicate resolution audit records")
    public List<DuplicateResolutionService.ResolutionHistoryView> history(
            @RequestParam(defaultValue = "30") int limit
    ) {
        return resolutionService.listHistory(AuthContext.requireAuthenticated(), limit);
    }

    @PostMapping("/files/{mediaFileId}/attach")
    @Operation(summary = "Attach an existing media file onto another work (multi-format / dual-slot)")
    public DuplicateResolutionService.FileReparentResult attachFile(
            @PathVariable String mediaFileId,
            @RequestBody DuplicateResolutionService.AttachFileRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return resolutionService.attachFile(principal, mediaFileId, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/files/{mediaFileId}/detach")
    @Operation(summary = "Detach a media file from a multi-file work into a new independent work")
    public DuplicateResolutionService.FileReparentResult detachFile(
            @PathVariable String mediaFileId,
            @RequestBody(required = false) DuplicateResolutionService.DetachFileRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return resolutionService.detachFile(principal, mediaFileId, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }
}
