package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.ingestion.HybridWatcherService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.TaskExecutionTracker;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class LibraryController {

    public record AssignUsersRequest(List<String> userIds) {}

    private final LibraryService libraryService;
    private final LibraryScannerService scannerService;
    private final HybridWatcherService watcherService;
    private final TaskExecutionTracker taskTracker;
    private final AuditService auditService;

    public LibraryController(
            LibraryService libraryService,
            LibraryScannerService scannerService,
            HybridWatcherService watcherService,
            TaskExecutionTracker taskTracker,
            AuditService auditService
    ) {
        this.libraryService = libraryService;
        this.scannerService = scannerService;
        this.watcherService = watcherService;
        this.taskTracker = taskTracker;
        this.auditService = auditService;
    }

    @GetMapping("/libraries")
    public List<LibraryService.LibraryView> listLibraries() {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return libraryService.listAccessible(principal);
    }

    @GetMapping("/libraries/{id}")
    public LibraryService.LibraryView getLibrary(@PathVariable String id) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        if (!libraryService.resolveAccessibleLibraryIds(principal).contains(id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access to this library is restricted");
        }
        return libraryService.getById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found"));
    }

    @PostMapping("/libraries")
    @ResponseStatus(HttpStatus.CREATED)
    public LibraryService.LibraryView createLibrary(@RequestBody LibraryService.CreateLibraryInput input, HttpServletRequest req) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        LibraryService.LibraryView created = libraryService.create(input);
        watcherService.refreshWatchRegistrations();
        auditService.record(AuditAction.LIBRARY_CREATED, "INFO", actor, "LIBRARY", created.id(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("name", created.name()));
        return created;
    }

    @PatchMapping("/libraries/{id}")
    public LibraryService.LibraryView updateLibrary(
            @PathVariable String id,
            @RequestBody LibraryService.CreateLibraryInput input,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        LibraryService.LibraryView updated = libraryService.update(id, input);
        watcherService.refreshWatchRegistrations();
        auditService.record(AuditAction.LIBRARY_UPDATED, "INFO", actor, "LIBRARY", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("name", updated.name()));
        return updated;
    }

    @PutMapping("/libraries/{id}/users")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void assignUsers(@PathVariable String id, @RequestBody AssignUsersRequest body) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        libraryService.replaceAssignedUsers(id, body.userIds());
    }

    @DeleteMapping("/libraries/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteLibrary(@PathVariable String id, HttpServletRequest req) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        libraryService.delete(id);
        auditService.record(AuditAction.LIBRARY_DELETED, "WARN", actor, "LIBRARY", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of());
    }

    @PostMapping("/libraries/{id}/scan")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> scanLibrary(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestParam(defaultValue = "false") boolean sync,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        auditService.record(AuditAction.LIBRARY_SCAN_STARTED, "INFO", actor, "LIBRARY", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("force", force, "sync", sync));
        if (sync) {
            LibraryScannerService.ScanSummary summary = scannerService.scanLibrarySync(id, force, null);
            return Map.of("status", "COMPLETED", "summary", summary);
        }
        String taskId = scannerService.triggerAsyncScan(id, force, actor.username());
        return Map.of("status", "STARTED", "taskId", taskId);
    }

    @GetMapping("/fs/browse")
    public List<LibraryService.DirectoryEntry> browseDirectories(@RequestParam(required = false) String path) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        return libraryService.browseConfinedDirectory(path);
    }

    @PostMapping("/watcher/notify")
    public Map<String, Object> watcherNotify(@RequestBody HybridWatcherService.WatcherNotification notification) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_LIBRARY);
        return watcherService.handleExternalWebhook(notification);
    }

    @GetMapping("/system/tasks")
    public List<TaskExecutionTracker.TaskView> listTasks(@RequestParam(defaultValue = "50") int limit) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_TASKS);
        return taskTracker.recentTasks(limit);
    }

    @PostMapping("/system/tasks/{id}/cancel")
    public Map<String, Object> cancelTask(@PathVariable String id) {
        AuthContext.requirePermission(Permission.CAN_ACCESS_TASKS);
        return Map.of("cancelled", taskTracker.cancel(id));
    }
}
