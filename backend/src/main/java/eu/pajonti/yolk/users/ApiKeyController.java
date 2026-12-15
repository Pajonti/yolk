package eu.pajonti.yolk.users;

import eu.pajonti.yolk.security.ApiKeyService;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/api-keys")
public class ApiKeyController {

    public record CreateApiKeyRequest(
            @NotBlank String name,
            String description,
            String userId,
            String expiresAt
    ) {}

    public record ToggleApiKeyRequest(boolean active) {}

    private final ApiKeyService apiKeyService;
    private final AuditService auditService;

    public ApiKeyController(ApiKeyService apiKeyService, AuditService auditService) {
        this.apiKeyService = apiKeyService;
        this.auditService = auditService;
    }

    @GetMapping
    public List<ApiKeyService.ApiKeyView> list() {
        AuthContext.requireAdmin();
        return apiKeyService.listKeys(null);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyService.CreatedApiKey create(@Valid @RequestBody CreateApiKeyRequest req, HttpServletRequest httpReq) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        String targetUserId = (req.userId() == null || req.userId().isBlank()) ? admin.userId() : req.userId();
        ApiKeyService.CreatedApiKey created = apiKeyService.createKey(
                targetUserId, admin.userId(), req.name(), req.description(), req.expiresAt()
        );
        auditService.record(AuditAction.API_KEY_CREATED, "INFO", admin, "API_KEY", created.key().id(),
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("name", created.key().name(), "targetUserId", targetUserId));
        return created;
    }

    @PatchMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void toggle(@PathVariable String id, @RequestBody ToggleApiKeyRequest req, HttpServletRequest httpReq) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        apiKeyService.setActive(id, req.active());
        auditService.record(AuditAction.API_KEY_UPDATED, "INFO", admin, "API_KEY", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("active", req.active()));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id, HttpServletRequest httpReq) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        apiKeyService.deleteKey(id);
        auditService.record(AuditAction.API_KEY_REVOKED, "WARN", admin, "API_KEY", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of());
    }
}
