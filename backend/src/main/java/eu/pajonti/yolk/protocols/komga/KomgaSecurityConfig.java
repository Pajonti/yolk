package eu.pajonti.yolk.protocols.komga;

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
import org.springframework.http.MediaType;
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
 * Dedicated @Order(6) SecurityFilterChain for Komga API compatibility (/komga/**).
 * Authenticates via HTTP Basic Auth (dedicated KOMGA credential) OR X-API-Key.
 * Strictly blocks REQUESTER accounts (403) and enforces komga.enabled + CAN_ACCESS_KOMGA.
 */
@Configuration
public class KomgaSecurityConfig {

    @Bean
    @Order(6)
    public SecurityFilterChain komgaSecurityFilterChain(
            HttpSecurity http,
            ProtocolCredentialService credentialService,
            ApiKeyService apiKeyService,
            SettingsRegistry settingsRegistry
    ) throws Exception {
        http
                .securityMatcher("/komga/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeUnauthorized(resp))
                        .accessDeniedHandler((req, resp, e) -> writeError(resp, HttpStatus.FORBIDDEN, "Komga access denied"))
                )
                .addFilterBefore(new KomgaAuthFilter(credentialService, apiKeyService, settingsRegistry), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static class KomgaAuthFilter extends OncePerRequestFilter {
        private static final int MAX_FAILURES = 30;

        private final ProtocolCredentialService credentialService;
        private final ApiKeyService apiKeyService;
        private final SettingsRegistry settingsRegistry;
        private final Cache<String, AtomicInteger> failureCounts = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(5))
                .maximumSize(10_000)
                .build();

        KomgaAuthFilter(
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
            if (!settingsRegistry.getBoolean("komga.enabled")) {
                writeError(resp, HttpStatus.SERVICE_UNAVAILABLE, "Komga API is disabled");
                return;
            }
            String ip = req.getRemoteAddr() == null ? "unknown" : req.getRemoteAddr();
            AtomicInteger fails = failureCounts.getIfPresent(ip);
            if (fails != null && fails.get() >= MAX_FAILURES) {
                writeError(resp, HttpStatus.TOO_MANY_REQUESTS, "Too many failed Komga auth attempts");
                return;
            }

            // 1. X-API-Key / X-Api-Key
            String apiKey = req.getHeader("X-API-Key");
            if (apiKey == null || apiKey.isBlank()) apiKey = req.getHeader("X-Api-Key");
            if (apiKey != null && !apiKey.isBlank()) {
                Optional<YolkPrincipal> principalOpt = apiKeyService.authenticateApiKey(apiKey.trim());
                if (principalOpt.isEmpty()) {
                    failureCounts.get(ip, k -> new AtomicInteger(0)).incrementAndGet();
                    writeUnauthorized(resp);
                    return;
                }
                YolkPrincipal p = principalOpt.get();
                if (p.isRequesterOnly() || !p.has(Permission.CAN_ACCESS_KOMGA)) {
                    writeError(resp, HttpStatus.FORBIDDEN, "Account not permitted to use Komga API");
                    return;
                }
                setAuth(p);
                chain.doFilter(req, resp);
                return;
            }

            // 2. HTTP Basic Auth (dedicated KOMGA credential)
            String authHeader = req.getHeader("Authorization");
            if (authHeader != null && authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    String decoded = new String(Base64.getDecoder().decode(authHeader.substring(6).trim()), StandardCharsets.UTF_8);
                    int sep = decoded.indexOf(':');
                    if (sep > 0) {
                        var outcome = credentialService.authenticateBasic("KOMGA", decoded.substring(0, sep), decoded.substring(sep + 1));
                        if (outcome.error() == ProtocolCredentialService.AuthError.NONE) {
                            setAuth(outcome.principal());
                            chain.doFilter(req, resp);
                            return;
                        }
                        if (outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_REQUESTER
                                || outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_PERMISSION) {
                            writeError(resp, HttpStatus.FORBIDDEN, "Account not permitted to use Komga API");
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
        resp.setHeader("WWW-Authenticate", "Basic realm=\"Yolk Komga API\"");
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.getWriter().write("{\"error\":\"Komga authentication required\"}");
    }

    private static void writeError(HttpServletResponse resp, HttpStatus status, String msg) throws IOException {
        resp.setStatus(status.value());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.getWriter().write("{\"error\":\"" + msg.replace("\"", "'") + "\"}");
    }
}
