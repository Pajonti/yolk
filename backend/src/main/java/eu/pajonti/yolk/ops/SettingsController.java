package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class SettingsController {

    private final SettingsRegistry registry;
    private final AuditService auditService;

    public SettingsController(SettingsRegistry registry, AuditService auditService) {
        this.registry = registry;
        this.auditService = auditService;
    }

    @GetMapping("/public-settings")
    public Map<String, Object> publicSettings() {
        return registry.publicSettings();
    }

    @GetMapping("/settings")
    public List<SettingsRegistry.SettingItemView> listSettings(@RequestParam(required = false) String q) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        return registry.listAll(q);
    }

    @PatchMapping("/settings")
    public List<SettingsRegistry.SettingItemView> patchSettings(
            @RequestBody Map<String, String> updates,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        List<SettingsRegistry.SettingItemView> updated = registry.updateBatch(updates, actor.username());
        auditService.record(AuditAction.SETTINGS_UPDATED, "INFO", actor, "SETTINGS", null,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("keys", updates.keySet()));
        return updated;
    }

    @PostMapping("/settings/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resetSettings(@RequestParam(required = false) String category, HttpServletRequest httpReq) {
        YolkPrincipal actor = AuthContext.requireAdmin();
        registry.resetCategory(category);
        auditService.record(AuditAction.SETTINGS_UPDATED, "WARN", actor, "SETTINGS", category,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("resetCategory", category == null ? "ALL" : category));
    }
}
