package eu.pajonti.yolk.ingestion.drop;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/drop")
public class YolkDropController {

    public record UpdateDropRequest(String targetLibraryId, Map<String, Object> metadata) {}
    public record BulkEditDropRequest(List<String> ids, String targetLibraryId, Map<String, Object> metadata) {}
    public record RegexPatternRequest(String regex, List<String> ids) {}
    public record FinalizeDropRequest(String libraryId, Map<String, Object> metadata) {}
    public record FinalizeBulkRequest(List<String> ids, String libraryId) {}

    private final YolkDropService dropService;
    private final AuditService auditService;

    public YolkDropController(YolkDropService dropService, AuditService auditService) {
        this.dropService = dropService;
        this.auditService = auditService;
    }

    @GetMapping("/files")
    public Map<String, Object> listFiles(@RequestParam(defaultValue = "PENDING_REVIEW") String status) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        return Map.of(
                "pendingCount", dropService.countPending(),
                "items", dropService.listDropFiles(status)
        );
    }

    @PostMapping("/scan")
    public Map<String, Object> scanNow() {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        int found = dropService.scanDropFolder();
        return Map.of("processed", found, "pendingCount", dropService.countPending());
    }

    @PatchMapping("/files/{id}")
    public YolkDropService.DropFileView updateFile(@PathVariable String id, @RequestBody UpdateDropRequest req) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        return dropService.updatePendingMetadata(id, req.targetLibraryId(), req.metadata());
    }

    @PostMapping("/files/bulk-edit")
    public List<YolkDropService.DropFileView> bulkEdit(@RequestBody BulkEditDropRequest req) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        return dropService.bulkUpdatePending(req.ids(), req.targetLibraryId(), req.metadata());
    }

    @PostMapping("/regex/preview")
    public List<YolkDropService.RegexPreviewItem> previewRegex(@RequestBody RegexPatternRequest req) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        return dropService.previewRegexPattern(req.regex(), req.ids());
    }

    @PostMapping("/regex/apply")
    public Map<String, Object> applyRegex(@RequestBody RegexPatternRequest req) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        int matched = dropService.applyRegexPattern(req.regex(), req.ids());
        return Map.of("matched", matched);
    }

    @PostMapping("/files/{id}/finalize")
    public YolkDropService.DropFileView finalizeFile(
            @PathVariable String id,
            @RequestBody(required = false) FinalizeDropRequest req,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        YolkDropService.DropFileView view = dropService.finalizeFile(
                id, req != null ? req.libraryId() : null, req != null ? req.metadata() : null
        );
        auditService.record(AuditAction.DROP_FINALIZED, "INFO", actor, "DROP", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("workId", view.finalWorkId() == null ? "" : view.finalWorkId()));
        return view;
    }

    @PostMapping("/files/finalize-bulk")
    public List<YolkDropService.DropFileView> finalizeBulk(@RequestBody FinalizeBulkRequest req, HttpServletRequest httpReq) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        List<YolkDropService.DropFileView> done = dropService.finalizeBulk(req.ids(), req.libraryId());
        auditService.record(AuditAction.DROP_FINALIZED, "INFO", actor, "DROP", "bulk",
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of("count", done.size()));
        return done;
    }

    @DeleteMapping("/files/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void rejectFile(
            @PathVariable String id,
            @RequestParam(defaultValue = "true") boolean deleteFromDisk,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_ACCESS_DROP);
        dropService.rejectFile(id, deleteFromDisk);
        auditService.record(AuditAction.DROP_REJECTED, "INFO", actor, "DROP", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of("deleteFromDisk", deleteFromDisk));
    }
}
