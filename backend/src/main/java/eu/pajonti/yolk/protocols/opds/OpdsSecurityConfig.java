package eu.pajonti.yolk.protocols.opds;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.koreader.ProtocolCredentialService;
import eu.pajonti.yolk.security.ApiKeyService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated @Order(5) SecurityFilterChain for OPDS 1.2 (/opds/**).
 * Authenticates via HTTP Basic Auth (dedicated OPDS protocol credential) OR X-Api-Key.
 * Strictly blocks REQUESTER accounts (403) and enforces opds.enabled + CAN_ACCESS_OPDS.
 */
@Configuration
public class OpdsSecurityConfig {

    public static final String ATTR_OPDS_CREDENTIAL = "yolk.opds.credential";

    @Bean
    @Order(5)
    public SecurityFilterChain opdsSecurityFilterChain(
            HttpSecurity http,
            ProtocolCredentialService credentialService,
            ApiKeyService apiKeyService,
            SettingsRegistry settingsRegistry
    ) throws Exception {
        http
                .securityMatcher("/opds/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeUnauthorized(resp))
                        .accessDeniedHandler((req, resp, e) -> resp.sendError(HttpStatus.FORBIDDEN.value(), "OPDS access denied"))
                )
                .addFilterBefore(new OpdsAuthFilter(credentialService, apiKeyService, settingsRegistry), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static class OpdsAuthFilter extends OncePerRequestFilter {
        private static final int MAX_FAILURES = 30;

        private final ProtocolCredentialService credentialService;
        private final ApiKeyService apiKeyService;
        private final SettingsRegistry settingsRegistry;
        private final Cache<String, AtomicInteger> failureCounts = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(5))
                .maximumSize(10_000)
                .build();

        OpdsAuthFilter(
                ProtocolCredentialService credentialService,
                ApiKeyService apiKeyService,
                SettingsRegistry settingsRegistry
        ) {
            this.credentialService = credentialService;
            this.apiKeyService = apiKeyService;
            this.settingsRegistry = settingsRegistry;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            if (!settingsRegistry.getBoolean("opds.enabled")) {
                resp.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
                resp.getWriter().write("OPDS catalog is disabled");
                return;
            }
            String ip = req.getRemoteAddr() == null ? "unknown" : req.getRemoteAddr();
            AtomicInteger fails = failureCounts.getIfPresent(ip);
            if (fails != null && fails.get() >= MAX_FAILURES) {
                resp.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                resp.getWriter().write("Too many failed OPDS auth attempts");
                return;
            }

            // 1. Try X-Api-Key
            String apiKey = req.getHeader("X-Api-Key");
            if (apiKey == null || apiKey.isBlank()) apiKey = req.getHeader("X-API-Key");
            if (apiKey != null && !apiKey.isBlank()) {
                Optional<YolkPrincipal> principalOpt = apiKeyService.authenticateApiKey(apiKey.trim());
                if (principalOpt.isEmpty()) {
                    failureCounts.get(ip, k -> new AtomicInteger(0)).incrementAndGet();
                    writeUnauthorized(resp);
                    return;
                }
                YolkPrincipal p = principalOpt.get();
                if (p.isRequesterOnly() || !p.has(Permission.CAN_ACCESS_OPDS)) {
                    resp.setStatus(HttpStatus.FORBIDDEN.value());
                    resp.getWriter().write("Account not permitted to access OPDS");
                    return;
                }
                setAuth(p);
                chain.doFilter(req, resp);
                return;
            }

            // 2. Try HTTP Basic Auth against OPDS protocol credential
            String authHeader = req.getHeader("Authorization");
            if (authHeader != null && authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    String decoded = new String(Base64.getDecoder().decode(authHeader.substring(6).trim()), StandardCharsets.UTF_8);
                    int sep = decoded.indexOf(':');
                    if (sep > 0) {
                        var outcome = credentialService.authenticateBasic("OPDS", decoded.substring(0, sep), decoded.substring(sep + 1));
                        if (outcome.error() == ProtocolCredentialService.AuthError.NONE) {
                            setAuth(outcome.principal());
                            req.setAttribute(ATTR_OPDS_CREDENTIAL, outcome.credential());
                            chain.doFilter(req, resp);
                            return;
                        }
                        if (outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_REQUESTER
                                || outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_PERMISSION) {
                            resp.setStatus(HttpStatus.FORBIDDEN.value());
                            resp.getWriter().write("Account not permitted to access OPDS");
                            return;
                        }
                    }
                } catch (IllegalArgumentException ignored) {}
                failureCounts.get(ip, k -> new AtomicInteger(0)).incrementAndGet();
            }

            writeUnauthorized(resp);
        }

        private static void setAuth(YolkPrincipal p) {
            List<SimpleGrantedAuthority> authorities = new ArrayList<>();
            authorities.add(new SimpleGrantedAuthority("ROLE_" + p.rolePreset().name()));
            if (p.isAdmin()) authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
            for (Permission perm : p.permissions()) {
                authorities.add(new SimpleGrantedAuthority("PERM_" + perm.name()));
            }
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(p, null, authorities)
            );
        }
    }

    private static void writeUnauthorized(HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpStatus.UNAUTHORIZED.value());
        resp.setHeader("WWW-Authenticate", "Basic realm=\"Yolk OPDS\"");
        resp.getWriter().write("OPDS authentication required");
    }
}
