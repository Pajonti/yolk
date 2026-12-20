package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.protocols.abs.AbsAuthController;
import eu.pajonti.yolk.protocols.abs.AbsTokenService;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Multi-layer security configuration (ADR-09 & ADR-11):
 * - Fail-closed validation when YOLK_AUTH_MODE=proxy without YOLK_TRUSTED_PROXIES.
 * - HostCheck anti-DNS-rebinding guard for local-only/disabled modes.
 * - Security headers (CSP, X-Content-Type-Options, Referrer-Policy, X-Frame-Options, HSTS).
 * - Multi-source authentication: X-Api-Key (blocked in query param on mutations), ForwardAuth (trusted CIDR),
 *   HMAC BFF cookie, and local-only/disabled fallback (never elevating a requester cookie).
 * - Double-submit CSRF (yolk_csrf cookie + X-CSRF-Token + X-Requested-With: yolk-ui).
 * - Closed-by-default RequesterAllowListFilter for REQUESTER accounts.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    private static final Set<String> SAFE_HTTP_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private static final Set<String> PUBLIC_API_PATHS = Set.of(
            "/health/live",
            "/health/ready",
            "/api/v1/auth/status",
            "/api/v1/setup",
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/auth/logout",
            "/api/v1/auth/oidc/login",
            "/api/v1/auth/oidc/callback",
            "/api/v1/auth/oidc/backchannel-logout",
            "/api/v1/auth/remote/init",
            "/api/v1/auth/remote/poll",
            "/api/v1/auth/remote/detect",
            "/api/v1/public-settings",
            "/kosync",
            "/api/docs",
            "/api/openapi.json",
            "/scalar.html"
    );

    private static final Set<String> REQUESTER_ALLOWED_PREFIXES = Set.of(
            "/api/v1/auth/",
            "/api/v1/me",
            "/api/v1/public-settings",
            "/api/v1/requests",
            "/health/"
    );

    private final YolkProperties properties;
    private final SessionService sessionService;
    private final ApiKeyService apiKeyService;
    private final UserService userService;
    private final AuditService auditService;
    private final AbsTokenService absTokenService;

    public SecurityConfig(
            YolkProperties properties,
            SessionService sessionService,
            ApiKeyService apiKeyService,
            UserService userService,
            AuditService auditService,
            AbsTokenService absTokenService
    ) {
        this.properties = properties;
        this.sessionService = sessionService;
        this.apiKeyService = apiKeyService;
        this.userService = userService;
        this.auditService = auditService;
        this.absTokenService = absTokenService;
    }

    @PostConstruct
    void validateStartupSecurityPosture() {
        YolkProperties.AuthMode mode = properties.auth().authMode();
        if (mode == YolkProperties.AuthMode.PROXY && properties.auth().trustedProxyList().isEmpty()) {
            throw new IllegalStateException(
                    "Fail-closed security gate: YOLK_AUTH_MODE=proxy requires explicit YOLK_TRUSTED_PROXIES CIDR configuration"
            );
        }
        log.info("Yolk authentication mode initialized: {}", mode);
    }

    @Bean
    @Order(2)
    public SecurityFilterChain absSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/abs/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/abs/ping", "/abs/status", "/abs/login").permitAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeJsonError(resp, HttpStatus.UNAUTHORIZED, "ABS authentication required"))
                        .accessDeniedHandler((req, resp, e) -> writeJsonError(resp, HttpStatus.FORBIDDEN, "ABS access denied"))
                )
                .addFilterBefore(new SecurityHeadersFilter(), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new AbsAuthFilter(absTokenService), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    @Order(10)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.frameOptions(frame -> frame.disable()))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health/live", "/health/ready", "/actuator/health", "/actuator/prometheus").permitAll()
                        .requestMatchers("/api/v1/auth/status", "/api/v1/setup", "/api/v1/auth/login",
                                "/api/v1/auth/refresh", "/api/v1/auth/logout",
                                "/api/v1/auth/oidc/login", "/api/v1/auth/oidc/callback",
                                "/api/v1/auth/oidc/backchannel-logout",
                                "/api/v1/auth/remote/init", "/api/v1/auth/remote/poll", "/api/v1/auth/remote/detect",
                                "/api/v1/public-settings", "/kosync", "/lite", "/lite/**",
                                "/api/docs", "/api/openapi.json", "/scalar.html").permitAll()
                        .requestMatchers("/", "/setup", "/login", "/account/**", "/admin/**",
                                "/catalog", "/libraries/**", "/works/**", "/series/**", "/authors/**",
                                "/shelves/**", "/magic-shelves/**", "/unshelved", "/drop", "/notebook",
                                "/podcasts", "/podcasts/**", "/playlists", "/protocols", "/protocols/**",
                                "/read/**", "/pdf-reader-frame", "/pdf-reader-frame/**",
                                "/index.html", "/assets/**", "/theme-bootstrap.js", "/manifest.webmanifest",
                                "/favicon.ico", "/favicon.svg", "/ws").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Authentication required"))
                        .accessDeniedHandler((req, resp, e) -> writeJsonError(resp, HttpStatus.FORBIDDEN, "Access denied"))
                )
                .addFilterBefore(new SecurityHeadersFilter(), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new HostCheckFilter(properties), UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new YolkAuthFilter(), UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new CsrfDoubleSubmitFilter(), YolkAuthFilter.class)
                .addFilterAfter(new RequesterAllowListFilter(), CsrfDoubleSubmitFilter.class);

        return http.build();
    }

    private static class AbsAuthFilter extends OncePerRequestFilter {
        private final AbsTokenService absTokenService;

        AbsAuthFilter(AbsTokenService absTokenService) {
            this.absTokenService = absTokenService;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            if (!absTokenService.isAdapterEnabled()) {
                writeJsonError(resp, HttpStatus.SERVICE_UNAVAILABLE, "Audiobookshelf adapter is disabled");
                return;
            }
            String path = relativePath(req);
            if ("/abs/ping".equals(path) || "/abs/status".equals(path) || "/abs/login".equals(path)) {
                chain.doFilter(req, resp);
                return;
            }

            String token = null;
            String authHeader = req.getHeader("Authorization");
            if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = authHeader.substring(7).trim();
            } else if (isSafeAbsQueryTokenPath(req, path)) {
                String qTok = req.getParameter("token");
                if (qTok != null && !qTok.isBlank()) {
                    token = qTok.trim();
                }
            }

            if (token == null || token.isBlank()) {
                writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Missing ABS Bearer token");
                return;
            }

            AbsTokenService.TokenResolution res = absTokenService.resolveToken(token);
            switch (res.error()) {
                case DISABLED -> {
                    writeJsonError(resp, HttpStatus.SERVICE_UNAVAILABLE, "Audiobookshelf adapter is disabled");
                    return;
                }
                case FORBIDDEN_REQUESTER -> {
                    writeJsonError(resp, HttpStatus.FORBIDDEN, "Requester accounts cannot access /abs");
                    return;
                }
                case FORBIDDEN_NO_LISTEN -> {
                    writeJsonError(resp, HttpStatus.FORBIDDEN, "Missing CAN_LISTEN permission");
                    return;
                }
                case INVALID -> {
                    writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Invalid or expired ABS token");
                    return;
                }
                case NONE -> {
                    YolkPrincipal principal = res.principal();
                    List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>();
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + principal.rolePreset().name()));
                    if (principal.isAdmin()) {
                        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
                    }
                    for (Permission perm : principal.permissions()) {
                        authorities.add(new SimpleGrantedAuthority("PERM_" + perm.name()));
                    }
                    var auth = new UsernamePasswordAuthenticationToken(principal, null, authorities);
                    SecurityContextHolder.getContext().setAuthentication(auth);
                    req.setAttribute(AbsAuthController.ATTR_ABS_RAW_TOKEN, res.rawToken());
                    chain.doFilter(req, resp);
                }
            }
        }

        private static boolean isSafeAbsQueryTokenPath(HttpServletRequest req, String path) {
            if (!"GET".equalsIgnoreCase(req.getMethod()) && !"HEAD".equalsIgnoreCase(req.getMethod())) {
                return false;
            }
            return path.startsWith("/abs/hls/")
                    || (path.startsWith("/abs/api/items/") && (path.endsWith("/cover") || path.contains("/file/")));
        }
    }

    private static class SecurityHeadersFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
            String path = relativePath(req);
            if (path.startsWith("/pdf-reader-frame")) {
                // ADR-06: Isolated COOP/COEP context strictly for @embedpdf/pdfium WASM
                resp.setHeader("Cross-Origin-Opener-Policy", "same-origin");
                resp.setHeader("Cross-Origin-Embedder-Policy", "credentialless");
                resp.setHeader("X-Frame-Options", "SAMEORIGIN");
                resp.setHeader("Content-Security-Policy",
                        "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self' blob:; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data: blob:; connect-src 'self' blob:; frame-ancestors 'self'; base-uri 'self'");
            } else {
                resp.setHeader("X-Frame-Options", "DENY");
                if (path.startsWith("/api/docs") || path.equals("/scalar.html")) {
                    resp.setHeader("Content-Security-Policy",
                            "default-src 'self'; script-src 'self' https://cdn.jsdelivr.net 'unsafe-inline'; style-src 'self' 'unsafe-inline' https://cdn.jsdelivr.net; img-src 'self' data: https:; font-src 'self' data: https://cdn.jsdelivr.net;");
                } else {
                    resp.setHeader("Content-Security-Policy",
                            "default-src 'self'; img-src 'self' data: blob:; font-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; script-src 'self' blob:; worker-src 'self' blob:; frame-src 'self' blob:; connect-src 'self' blob: ws: wss:; frame-ancestors 'none'; base-uri 'self'; form-action 'self'");
                }
            }
            if (req.isSecure()) {
                resp.setHeader("Strict-Transport-Security", "max-age=63072000; includeSubDomains");
            }
            chain.doFilter(req, resp);
        }
    }

    private static class HostCheckFilter extends OncePerRequestFilter {
        private final YolkProperties properties;

        HostCheckFilter(YolkProperties properties) {
            this.properties = properties;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            YolkProperties.AuthMode mode = properties.auth().authMode();
            if (mode == YolkProperties.AuthMode.LOCAL_ONLY || mode == YolkProperties.AuthMode.DISABLED) {
                List<String> allowed = properties.auth().allowedHostList();
                String hostHeader = req.getHeader("Host");
                String bareHost = hostHeader == null ? "" : hostHeader.split(":")[0].trim().toLowerCase();
                boolean isLocalHost = bareHost.equals("localhost") || bareHost.equals("127.0.0.1") || bareHost.equals("[::1]");
                boolean explicitlyAllowed = allowed.stream().anyMatch(h -> h.equalsIgnoreCase(bareHost));
                if (!isLocalHost && !explicitlyAllowed) {
                    writeJsonError(resp, HttpStatus.FORBIDDEN, "Host header rejected by anti-DNS-rebinding policy");
                    return;
                }
            }
            chain.doFilter(req, resp);
        }
    }

    private class YolkAuthFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            String method = req.getMethod();
            // Reject ?apikey= query param on state-mutating requests (ADR-09/Bindery rule)
            if (!SAFE_HTTP_METHODS.contains(method) && req.getParameter("apikey") != null) {
                writeJsonError(resp, HttpStatus.BAD_REQUEST, "API key must be passed in X-Api-Key header on mutating requests");
                return;
            }

            Optional<YolkPrincipal> principal = Optional.empty();

            // 1. X-Api-Key header
            String apiKeyHeader = req.getHeader("X-Api-Key");
            if (apiKeyHeader != null && !apiKeyHeader.isBlank()) {
                principal = apiKeyService.authenticateApiKey(apiKeyHeader.trim());
            }

            // 2. ForwardAuth Proxy mode (trusted CIDR only)
            if (principal.isEmpty() && properties.auth().authMode() == YolkProperties.AuthMode.PROXY) {
                principal = authenticateForwardProxy(req);
            }

            // 3. BFF HMAC Cookie
            if (principal.isEmpty()) {
                String sessionCookie = SessionService.extractCookie(req, SessionService.COOKIE_SESSION);
                if (sessionCookie != null && !sessionCookie.isBlank()) {
                    principal = sessionService.authenticateCookie(sessionCookie);
                }
            }

            // 4. Local-only / Disabled mode fallback (ONLY if no cookie already authenticated a lower role)
            if (principal.isEmpty() && (properties.auth().authMode() == YolkProperties.AuthMode.DISABLED
                    || (properties.auth().authMode() == YolkProperties.AuthMode.LOCAL_ONLY && isPrivateOrLoopback(req.getRemoteAddr())))) {
                principal = resolveFirstAdminBypass();
            }

            if (principal.isPresent()) {
                setSecurityContext(principal.get());
            }

            chain.doFilter(req, resp);
        }

        private Optional<YolkPrincipal> authenticateForwardProxy(HttpServletRequest req) {
            if (!matchesAnyCidr(req.getRemoteAddr(), properties.auth().trustedProxyList())) {
                return Optional.empty();
            }
            String remoteUser = req.getHeader(properties.auth().proxyHeaderUser());
            if (remoteUser == null || remoteUser.isBlank()) {
                return Optional.empty();
            }
            Optional<UsersRecord> userOpt = userService.findRecordByUsername(remoteUser.trim());
            if (userOpt.isEmpty() && properties.auth().proxyAutoCreateUsers()) {
                String email = req.getHeader(properties.auth().proxyHeaderEmail());
                String displayName = req.getHeader(properties.auth().proxyHeaderName());
                String groupsHeader = req.getHeader(properties.auth().proxyHeaderGroups());
                String adminGroup = properties.auth().proxyAdminGroup();
                boolean isAdmin = adminGroup != null && !adminGroup.isBlank() && groupsHeader != null
                        && Arrays.stream(groupsHeader.split("[,;\\s]+")).anyMatch(g -> g.equalsIgnoreCase(adminGroup.trim()));
                var created = userService.createUser(remoteUser.trim(), displayName, email, null,
                        isAdmin ? RolePreset.ADMIN : RolePreset.USER, null, "PROXY", null, null);
                auditService.recordAnonymous(AuditAction.PROXY_AUTH_PROVISIONED, "INFO", created.username(),
                        req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("rolePreset", created.rolePreset().name()));
                userOpt = userService.findRecordById(created.id());
            }
            return userOpt.filter(u -> u.getIsActive() == 1)
                    .map(u -> userService.toPrincipal(u, "proxy", YolkPrincipal.AuthSource.PROXY));
        }

        private Optional<YolkPrincipal> resolveFirstAdminBypass() {
            return userService.listUsers().stream()
                    .filter(u -> u.active() && u.rolePreset().isAdminOrRoot())
                    .findFirst()
                    .flatMap(u -> userService.findRecordById(u.id()))
                    .map(r -> userService.toPrincipal(r, "local-bypass", YolkPrincipal.AuthSource.LOCAL_BYPASS));
        }

        private void setSecurityContext(YolkPrincipal yp) {
            List<SimpleGrantedAuthority> authorities = yp.permissions().stream()
                    .map(p -> new SimpleGrantedAuthority("PERM_" + p.name()))
                    .toList();
            var auth = new UsernamePasswordAuthenticationToken(yp, null, authorities);
            SecurityContextHolder.getContext().setAuthentication(auth);
        }
    }

    private static class CsrfDoubleSubmitFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            if (SAFE_HTTP_METHODS.contains(req.getMethod())) {
                chain.doFilter(req, resp);
                return;
            }
            String path = relativePath(req);
            if (PUBLIC_API_PATHS.contains(path)) {
                chain.doFilter(req, resp);
                return;
            }
            Optional<YolkPrincipal> current = AuthContext.current();
            if (current.isEmpty() || current.get().authSource() != YolkPrincipal.AuthSource.COOKIE) {
                chain.doFilter(req, resp);
                return;
            }
            String cookieCsrf = SessionService.extractCookie(req, SessionService.COOKIE_CSRF);
            if (path.startsWith("/lite/")) {
                String formCsrf = req.getParameter("_csrf");
                if (cookieCsrf == null || cookieCsrf.isBlank() || !cookieCsrf.equals(formCsrf)) {
                    writeJsonError(resp, HttpStatus.FORBIDDEN, "Invalid or missing CSRF token for Lite form");
                    return;
                }
                chain.doFilter(req, resp);
                return;
            }
            String headerCsrf = req.getHeader("X-CSRF-Token");
            String requestedWith = req.getHeader("X-Requested-With");

            if (cookieCsrf == null || cookieCsrf.isBlank()
                    || !cookieCsrf.equals(headerCsrf)
                    || !"yolk-ui".equals(requestedWith)) {
                writeJsonError(resp, HttpStatus.FORBIDDEN, "Invalid or missing CSRF verification headers");
                return;
            }
            chain.doFilter(req, resp);
        }
    }

    /**
     * Closed-by-default route allowlist for REQUESTER accounts (Bindery defense-in-depth).
     */
    private static class RequesterAllowListFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            Optional<YolkPrincipal> current = AuthContext.current();
            if (current.isEmpty() || !current.get().isRequesterOnly()) {
                chain.doFilter(req, resp);
                return;
            }
            String rawUri = req.getRequestURI();
            if (rawUri.contains("..") || rawUri.contains("//") || rawUri.contains("\\") || rawUri.contains("%")) {
                writeJsonError(resp, HttpStatus.FORBIDDEN, "Malformed path rejected for requester account");
                return;
            }
            String path = relativePath(req);
            if (!path.startsWith("/api/")) {
                chain.doFilter(req, resp);
                return;
            }
            boolean allowed = REQUESTER_ALLOWED_PREFIXES.stream().anyMatch(path::startsWith);
            if (!allowed) {
                writeJsonError(resp, HttpStatus.FORBIDDEN, "Endpoint not permitted for requester role");
                return;
            }
            chain.doFilter(req, resp);
        }
    }

    public static boolean matchesAnyCidr(String remoteIp, List<String> cidrs) {
        if (remoteIp == null || cidrs == null || cidrs.isEmpty()) {
            return false;
        }
        try {
            InetAddress remote = InetAddress.getByName(remoteIp);
            for (String entry : cidrs) {
                if (matchesCidr(remote, entry)) {
                    return true;
                }
            }
        } catch (UnknownHostException ignored) {
            return false;
        }
        return false;
    }

    private static boolean matchesCidr(InetAddress addr, String cidr) {
        try {
            String[] parts = cidr.split("/");
            InetAddress network = InetAddress.getByName(parts[0].trim());
            byte[] aBytes = addr.getAddress();
            byte[] nBytes = network.getAddress();
            if (aBytes.length != nBytes.length) {
                return false;
            }
            int prefixLen = parts.length == 2 ? Integer.parseInt(parts[1].trim()) : aBytes.length * 8;
            int fullBytes = prefixLen / 8;
            int remBits = prefixLen % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (aBytes[i] != nBytes[i]) {
                    return false;
                }
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (aBytes[fullBytes] & mask) == (nBytes[fullBytes] & mask);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPrivateOrLoopback(String remoteIp) {
        try {
            InetAddress addr = InetAddress.getByName(remoteIp);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static String relativePath(HttpServletRequest req) {
        String uri = req.getRequestURI();
        String ctx = req.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            return uri.substring(ctx.length());
        }
        return uri;
    }

    private static void writeJsonError(HttpServletResponse resp, HttpStatus status, String detail) throws IOException {
        resp.setStatus(status.value());
        resp.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        resp.getWriter().write("{\"title\":\"" + status.getReasonPhrase() + "\",\"status\":" + status.value() + ",\"detail\":\"" + detail.replace("\"", "'") + "\"}");
    }
}
