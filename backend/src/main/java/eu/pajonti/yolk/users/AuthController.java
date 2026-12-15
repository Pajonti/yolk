package eu.pajonti.yolk.users;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.security.Argon2PasswordService;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.AuthRateLimiter;
import eu.pajonti.yolk.security.OidcService;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1")
public class AuthController {

    public record AuthStatusResponse(
            boolean initialized,
            String authMode,
            boolean oidcEnabled,
            boolean ssoOnly,
            String oidcButtonLabel,
            String version
    ) {}

    public record SetupRequest(
            @NotBlank @Size(min = 2, max = 64) String username,
            String displayName,
            String email,
            @NotBlank @Size(min = 8, max = 128) String password
    ) {}

    public record LoginRequest(
            @NotBlank String username,
            @NotBlank String password,
            boolean rememberMe
    ) {}

    public record UpdateProfileRequest(
            String displayName,
            String email,
            String locale,
            String theme,
            String themeAccent,
            Boolean oledDark,
            String uiFont
    ) {}

    public record ChangePasswordRequest(
            String currentPassword,
            @NotBlank @Size(min = 8, max = 128) String newPassword
    ) {}

    private final UserService userService;
    private final Argon2PasswordService passwordService;
    private final SessionService sessionService;
    private final AuthRateLimiter rateLimiter;
    private final OidcService oidcService;
    private final AuditService auditService;
    private final YolkProperties properties;

    public AuthController(
            UserService userService,
            Argon2PasswordService passwordService,
            SessionService sessionService,
            AuthRateLimiter rateLimiter,
            OidcService oidcService,
            AuditService auditService,
            YolkProperties properties
    ) {
        this.userService = userService;
        this.passwordService = passwordService;
        this.sessionService = sessionService;
        this.rateLimiter = rateLimiter;
        this.oidcService = oidcService;
        this.auditService = auditService;
        this.properties = properties;
    }

    @GetMapping("/auth/status")
    public AuthStatusResponse status() {
        OidcService.OidcConfigView oidc = oidcService.getConfigView();
        return new AuthStatusResponse(
                userService.isInitialized(),
                properties.auth().authMode().name(),
                oidc.enabled(),
                oidc.ssoOnly(),
                oidc.buttonLabel(),
                properties.version()
        );
    }

    @PostMapping("/setup")
    @ResponseStatus(HttpStatus.CREATED)
    public UserService.UserSummary setup(
            @Valid @RequestBody SetupRequest request,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp
    ) {
        UserService.UserSummary root = userService.createRootUser(
                request.username(), request.displayName(), request.email(), request.password()
        );
        UsersRecord record = userService.findRecordById(root.id()).orElseThrow();
        SessionService.IssuedSession issued = sessionService.createSession(record, true, httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"));
        sessionService.writeAuthCookies(httpReq, httpResp, issued);
        auditService.record(AuditAction.SETUP_COMPLETED, "INFO",
                userService.toPrincipal(record, issued.sessionId(), YolkPrincipal.AuthSource.COOKIE),
                "USER", root.id(), httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of());
        return root;
    }

    @PostMapping("/auth/login")
    public UserService.UserSummary login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp
    ) {
        OidcService.OidcConfigView oidc = oidcService.getConfigView();
        if (oidc.ssoOnly()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Local login is disabled (SSO-only mode active)");
        }
        String ip = httpReq.getRemoteAddr();
        String ua = httpReq.getHeader("User-Agent");
        if (rateLimiter.isLoginBlocked(ip, request.username())) {
            auditService.recordAnonymous(AuditAction.LOGIN_RATE_LIMITED, "WARN", request.username(), ip, ua, Map.of());
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many failed login attempts; please try again later");
        }

        Optional<UsersRecord> userOpt = userService.findRecordByUsername(request.username());
        String encodedHash = userOpt.map(UsersRecord::getPasswordHash).orElse(null);
        boolean valid = passwordService.verifyOrDummy(request.password(), encodedHash);
        if (!valid || userOpt.isEmpty() || userOpt.get().getIsActive() != 1) {
            rateLimiter.recordLoginFailure(ip, request.username());
            auditService.recordAnonymous(AuditAction.LOGIN_FAILED, "WARN", request.username(), ip, ua, Map.of());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }

        UsersRecord user = userOpt.get();
        rateLimiter.resetLogin(ip, request.username());
        userService.touchLastSeen(user.getId());
        SessionService.IssuedSession issued = sessionService.createSession(user, request.rememberMe(), ip, ua);
        sessionService.writeAuthCookies(httpReq, httpResp, issued);
        auditService.record(AuditAction.LOGIN_SUCCESS, "INFO",
                userService.toPrincipal(user, issued.sessionId(), YolkPrincipal.AuthSource.COOKIE),
                "SESSION", issued.sessionId(), ip, ua, Map.of("rememberMe", request.rememberMe()));
        return userService.getUserSummary(user.getId()).orElseThrow();
    }

    @PostMapping("/auth/refresh")
    public Map<String, Object> refresh(HttpServletRequest httpReq, HttpServletResponse httpResp) {
        String ip = httpReq.getRemoteAddr();
        String ua = httpReq.getHeader("User-Agent");
        if (rateLimiter.isRefreshBlocked(ip)) {
            auditService.recordAnonymous(AuditAction.REFRESH_RATE_LIMITED, "WARN", null, ip, ua, Map.of());
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many refresh attempts");
        }
        String rawRefresh = SessionService.extractCookie(httpReq, SessionService.COOKIE_REFRESH);
        Optional<SessionService.IssuedSession> rotated = sessionService.rotateRefreshToken(rawRefresh, ip, ua);
        if (rotated.isEmpty()) {
            rateLimiter.recordRefreshFailure(ip);
            auditService.recordAnonymous(AuditAction.REFRESH_FAILED, "WARN", null, ip, ua, Map.of());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired refresh token");
        }
        sessionService.writeAuthCookies(httpReq, httpResp, rotated.get());
        return Map.of("refreshed", true, "sessionId", rotated.get().sessionId());
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(
            @RequestParam(defaultValue = "false") boolean allDevices,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp
    ) {
        String currentCookie = SessionService.extractCookie(httpReq, SessionService.COOKIE_SESSION);
        AuthContext.current().ifPresent(principal -> {
            if (allDevices) {
                sessionService.revokeAllForUser(principal.userId(), currentCookie);
            } else if (principal.sessionId() != null) {
                sessionService.revokeSession(principal.userId(), principal.sessionId(), currentCookie);
            }
            auditService.record(AuditAction.LOGOUT, "INFO", principal, "SESSION", principal.sessionId(),
                    httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of("allDevices", allDevices));
        });
        sessionService.clearAuthCookies(httpReq, httpResp);
    }

    @GetMapping("/me")
    public UserService.UserSummary me() {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return userService.getUserSummary(principal.userId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
    }

    @PatchMapping("/me")
    public UserService.UserSummary updateMe(@RequestBody UpdateProfileRequest req) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return userService.updateProfile(
                principal.userId(),
                req.displayName(),
                req.email(),
                req.locale(),
                req.theme(),
                req.themeAccent(),
                req.oledDark(),
                req.uiFont()
        );
    }

    @PostMapping("/me/password")
    public Map<String, Object> changePassword(
            @Valid @RequestBody ChangePasswordRequest req,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        userService.changePassword(principal.userId(), req.currentPassword(), req.newPassword());

        // Issue a fresh session for the current device after revoking all old sessions
        UsersRecord updated = userService.findRecordById(principal.userId()).orElseThrow();
        SessionService.IssuedSession fresh = sessionService.createSession(
                updated, true, httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent")
        );
        sessionService.writeAuthCookies(httpReq, httpResp, fresh);
        auditService.record(AuditAction.USER_PASSWORD_CHANGED, "INFO", principal, "USER", principal.userId(),
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of());
        return Map.of("changed", true, "sessionEpoch", updated.getSessionEpoch());
    }

    @GetMapping("/me/sessions")
    public List<SessionService.SessionView> listMySessions() {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return sessionService.listUserSessions(principal.userId(), principal.sessionId());
    }

    @DeleteMapping("/me/sessions/{sessionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeMySession(@PathVariable String sessionId, HttpServletRequest httpReq) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        String currentCookie = sessionId.equals(principal.sessionId())
                ? SessionService.extractCookie(httpReq, SessionService.COOKIE_SESSION)
                : null;
        sessionService.revokeSession(principal.userId(), sessionId, currentCookie);
        auditService.record(AuditAction.SESSION_REVOKED, "INFO", principal, "SESSION", sessionId,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of());
    }
}
