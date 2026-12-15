package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class OidcController {

    private static final String COOKIE_OIDC_FLOW = "yolk_oidc_flow";

    public record OidcTestRequest(String issuerUrl) {}

    public record GroupMappingRequest(
            @NotBlank String groupName,
            @NotNull RolePreset rolePreset,
            String permissionsJson,
            String libraryIdsJson
    ) {}

    private final OidcService oidcService;
    private final SessionService sessionService;
    private final AuditService auditService;
    private final YolkProperties properties;

    public OidcController(
            OidcService oidcService,
            SessionService sessionService,
            AuditService auditService,
            YolkProperties properties
    ) {
        this.oidcService = oidcService;
        this.sessionService = sessionService;
        this.auditService = auditService;
        this.properties = properties;
    }

    @GetMapping("/auth/oidc/login")
    public void startLogin(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String callbackUrl = ServletUriComponentsBuilder.fromRequestUri(req)
                .replacePath(req.getContextPath() + "/api/v1/auth/oidc/callback")
                .replaceQuery(null)
                .build()
                .toUriString();
        OidcService.OidcFlowStart flow = oidcService.startAuthorizationFlow(callbackUrl);

        boolean secure = properties.auth().cookieSecure() || req.isSecure();
        ResponseCookie cookie = ResponseCookie.from(COOKIE_OIDC_FLOW, flow.signedFlowCookieValue())
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path(req.getContextPath().isEmpty() ? "/" : req.getContextPath())
                .maxAge(Duration.ofMinutes(10))
                .build();
        resp.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        resp.sendRedirect(flow.authorizationUrl());
    }

    @GetMapping("/auth/oidc/callback")
    public void callback(
            @RequestParam String code,
            @RequestParam String state,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        String callbackUrl = ServletUriComponentsBuilder.fromRequestUri(req)
                .replacePath(req.getContextPath() + "/api/v1/auth/oidc/callback")
                .replaceQuery(null)
                .build()
                .toUriString();
        String flowCookie = SessionService.extractCookie(req, COOKIE_OIDC_FLOW);
        SessionService.IssuedSession issued = oidcService.completeAuthorizationFlow(
                code, state, flowCookie, callbackUrl, req.getRemoteAddr(), req.getHeader("User-Agent")
        );
        sessionService.writeAuthCookies(req, resp, issued);

        ResponseCookie cleared = ResponseCookie.from(COOKIE_OIDC_FLOW, "")
                .httpOnly(true)
                .path(req.getContextPath().isEmpty() ? "/" : req.getContextPath())
                .maxAge(0)
                .build();
        resp.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
        resp.sendRedirect((req.getContextPath().isEmpty() ? "" : req.getContextPath()) + "/");
    }

    @PostMapping(value = "/auth/oidc/backchannel-logout", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    @ResponseStatus(HttpStatus.OK)
    public Map<String, Object> backchannelLogout(@RequestParam("logout_token") String logoutToken, HttpServletRequest req) {
        oidcService.handleBackchannelLogout(logoutToken, req.getRemoteAddr());
        return Map.of("status", "ok");
    }

    @GetMapping("/settings/oidc")
    public OidcService.OidcConfigView getOidcConfig() {
        AuthContext.requireAdmin();
        return oidcService.getConfigView();
    }

    @PostMapping("/settings/oidc/test")
    public OidcService.OidcDiagnosticResult testOidc(@RequestBody(required = false) OidcTestRequest req, HttpServletRequest httpReq) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        OidcService.OidcDiagnosticResult result = oidcService.testDiscovery(req != null ? req.issuerUrl() : null);
        auditService.record(AuditAction.OIDC_DIAGNOSTIC_TEST, result.ok() ? "INFO" : "WARN",
                admin, "OIDC", result.issuer(), httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("ok", result.ok(), "jwkCount", result.jwkKeyCount()));
        return result;
    }

    @GetMapping("/settings/oidc/group-mappings")
    public List<OidcService.GroupMappingView> listGroupMappings() {
        AuthContext.requireAdmin();
        return oidcService.listGroupMappings();
    }

    @PostMapping("/settings/oidc/group-mappings")
    public OidcService.GroupMappingView upsertGroupMapping(@Valid @RequestBody GroupMappingRequest req) {
        AuthContext.requireAdmin();
        return oidcService.upsertGroupMapping(req.groupName(), req.rolePreset(), req.permissionsJson(), req.libraryIdsJson());
    }

    @DeleteMapping("/settings/oidc/group-mappings/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteGroupMapping(@PathVariable String id) {
        AuthContext.requireAdmin();
        oidcService.deleteGroupMapping(id);
    }
}
