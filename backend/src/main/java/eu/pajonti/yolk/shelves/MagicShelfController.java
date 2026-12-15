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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/magic-shelves")
public class MagicShelfController {

    public record PreviewRuleRequest(String filterJson, int limit) {}

    private final MagicShelfService magicShelfService;
    private final AuditService auditService;

    public MagicShelfController(MagicShelfService magicShelfService, AuditService auditService) {
        this.magicShelfService = magicShelfService;
        this.auditService = auditService;
    }

    @GetMapping
    public List<MagicShelfService.MagicShelfView> list() {
        return magicShelfService.listVisible(AuthContext.requireAuthenticated());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MagicShelfService.MagicShelfView create(@RequestBody MagicShelfService.UpsertMagicShelfInput input, HttpServletRequest req) {
        YolkPrincipal actor = AuthContext.requireAuthenticated();
        MagicShelfService.MagicShelfView created = magicShelfService.create(actor, input);
        auditService.record(AuditAction.MAGIC_SHELF_CREATED, "INFO", actor, "MAGIC_SHELF", created.id(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("name", created.name()));
        return created;
    }

    @PatchMapping("/{id}")
    public MagicShelfService.MagicShelfView update(@PathVariable String id, @RequestBody MagicShelfService.UpsertMagicShelfInput input) {
        return magicShelfService.update(AuthContext.requireAuthenticated(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        magicShelfService.delete(AuthContext.requireAuthenticated(), id);
    }

    @GetMapping("/{id}/works")
    public List<CatalogService.WorkCardView> works(@PathVariable String id, @RequestParam(defaultValue = "60") int limit) {
        return magicShelfService.evaluateMagicShelf(AuthContext.requireAuthenticated(), id, limit);
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody PreviewRuleRequest req) {
        return magicShelfService.previewRule(AuthContext.requireAuthenticated(), req.filterJson(), req.limit());
    }
}
