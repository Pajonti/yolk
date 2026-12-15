package eu.pajonti.yolk.users;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.ContentRestrictionService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
import java.util.Set;

@RestController
@RequestMapping("/api/v1/users")
public class UsersController {

    public record CreateUserRequest(
            @NotBlank @Size(min = 2, max = 64) String username,
            String displayName,
            String email,
            @NotBlank @Size(min = 8, max = 128) String password,
            RolePreset rolePreset,
            Set<Permission> permissions
    ) {}

    public record AdminUpdateUserRequest(
            String displayName,
            String email,
            RolePreset rolePreset,
            Boolean active,
            Boolean locked,
            String resetPassword
    ) {}

    public record UpdatePermissionsRequest(Set<Permission> permissions) {}

    private final UserService userService;
    private final ContentRestrictionService restrictionService;
    private final AuditService auditService;

    public UsersController(
            UserService userService,
            ContentRestrictionService restrictionService,
            AuditService auditService
    ) {
        this.userService = userService;
        this.restrictionService = restrictionService;
        this.auditService = auditService;
    }

    @GetMapping
    public List<UserService.UserSummary> listUsers() {
        AuthContext.requireAdmin();
        return userService.listUsers();
    }

    @GetMapping("/{id}")
    public UserService.UserSummary getUser(@PathVariable String id) {
        AuthContext.requireAdmin();
        return userService.getUserSummary(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public UserService.UserSummary createUser(@Valid @RequestBody CreateUserRequest req, HttpServletRequest httpReq) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        UserService.UserSummary created = userService.createUser(
                req.username(), req.displayName(), req.email(), req.password(),
                req.rolePreset(), req.permissions(), "LOCAL", null, null
        );
        auditService.record(AuditAction.USER_CREATED, "INFO", admin, "USER", created.id(),
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("username", created.username(), "rolePreset", created.rolePreset().name()));
        return created;
    }

    @PatchMapping("/{id}")
    public UserService.UserSummary updateUser(
            @PathVariable String id,
            @RequestBody AdminUpdateUserRequest req,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        UserService.UserSummary updated = userService.adminUpdateUser(
                id, req.displayName(), req.email(), req.rolePreset(), req.active(), req.locked(), req.resetPassword()
        );
        auditService.record(AuditAction.USER_UPDATED, "INFO", admin, "USER", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("rolePreset", updated.rolePreset().name(), "active", updated.active()));
        return updated;
    }

    @PutMapping("/{id}/permissions")
    public UserService.UserSummary updatePermissions(
            @PathVariable String id,
            @RequestBody UpdatePermissionsRequest req,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        UserService.UserSummary updated = userService.updatePermissions(id, req.permissions() == null ? Set.of() : req.permissions());
        auditService.record(AuditAction.USER_PERMISSIONS_UPDATED, "INFO", admin, "USER", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("count", updated.permissions().size()));
        return updated;
    }

    @GetMapping("/{id}/restrictions")
    public List<ContentRestrictionService.RestrictionRule> listRestrictions(@PathVariable String id) {
        AuthContext.requireAdmin();
        return restrictionService.listForUser(id);
    }

    @PutMapping("/{id}/restrictions")
    public List<ContentRestrictionService.RestrictionRule> replaceRestrictions(
            @PathVariable String id,
            @RequestBody List<ContentRestrictionService.RestrictionRule> rules,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        List<ContentRestrictionService.RestrictionRule> saved = restrictionService.replaceForUser(id, rules);
        auditService.record(AuditAction.USER_RESTRICTIONS_UPDATED, "INFO", admin, "USER", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("ruleCount", saved.size()));
        return saved;
    }

    @GetMapping("/{id}/delete-impact")
    public UserService.DeleteImpact previewDelete(@PathVariable String id) {
        AuthContext.requireAdmin();
        return userService.previewDelete(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUser(
            @PathVariable String id,
            @RequestParam(defaultValue = "purge") String strategy,
            @RequestParam(required = false) String reassignTo,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        userService.deleteUser(id, strategy, reassignTo);
        auditService.record(AuditAction.USER_DELETED, "WARN", admin, "USER", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("strategy", strategy, "reassignTo", reassignTo == null ? "" : reassignTo));
    }
}
