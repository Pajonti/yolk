package eu.pajonti.yolk.shelves;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.security.AuthContext;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/shelves")
public class ShelfController {

    public record ReorderShelfRequest(List<String> workIds) {}

    private final ShelfService shelfService;
    private final AuditService auditService;

    public ShelfController(ShelfService shelfService, AuditService auditService) {
        this.shelfService = shelfService;
        this.auditService = auditService;
    }

    @GetMapping
    public List<ShelfService.ShelfView> list() {
        return shelfService.listAccessible(AuthContext.requireAuthenticated());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ShelfService.ShelfView create(@RequestBody ShelfService.UpsertShelfInput input, HttpServletRequest req) {
        YolkPrincipal actor = AuthContext.requireAuthenticated();
        ShelfService.ShelfView created = shelfService.create(actor, input);
        auditService.record(AuditAction.SHELF_CREATED, "INFO", actor, "SHELF", created.id(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("name", created.name()));
        return created;
    }

    @PatchMapping("/{id}")
    public ShelfService.ShelfView update(@PathVariable String id, @RequestBody ShelfService.UpsertShelfInput input) {
        return shelfService.update(AuthContext.requireAuthenticated(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        shelfService.delete(AuthContext.requireAuthenticated(), id);
    }

    @GetMapping("/{id}/works")
    public List<CatalogService.WorkCardView> works(@PathVariable String id) {
        return shelfService.listShelfWorks(AuthContext.requireAuthenticated(), id);
    }

    @PostMapping("/{id}/works/{workId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void addWork(@PathVariable String id, @PathVariable String workId) {
        shelfService.addWork(AuthContext.requireAuthenticated(), id, workId);
    }

    @DeleteMapping("/{id}/works/{workId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeWork(@PathVariable String id, @PathVariable String workId) {
        shelfService.removeWork(AuthContext.requireAuthenticated(), id, workId);
    }

    @PutMapping("/{id}/order")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reorder(@PathVariable String id, @RequestBody ReorderShelfRequest req) {
        shelfService.reorderWorks(AuthContext.requireAuthenticated(), id, req.workIds());
    }
}
