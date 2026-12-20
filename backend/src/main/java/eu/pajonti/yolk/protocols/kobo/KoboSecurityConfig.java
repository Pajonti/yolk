package eu.pajonti.yolk.protocols.kobo;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import eu.pajonti.yolk.ops.SettingsRegistry;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated @Order(4) SecurityFilterChain for Kobo Sync (/api/kobo/{token}/**).
 * Validates per-user revocable token, enforces kobo.sync_enabled, CAN_SYNC_KOBO,
 * blocks REQUESTER (403), and rate-limits invalid token attempts per IP.
 */
@Configuration
public class KoboSecurityConfig {

    public static final String ATTR_KOBO_SETTINGS = "yolk.kobo.settings";
    public static final String ATTR_KOBO_TOKEN = "yolk.kobo.token";

    @Bean
    @Order(4)
    public SecurityFilterChain koboSecurityFilterChain(
            HttpSecurity http,
            KoboSyncService koboSyncService,
            SettingsRegistry settingsRegistry
    ) throws Exception {
        http
                .securityMatcher("/api/kobo/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Invalid Kobo sync token"))
                        .accessDeniedHandler((req, resp, e) -> writeJsonError(resp, HttpStatus.FORBIDDEN, "Kobo sync access denied"))
                )
                .addFilterBefore(new KoboTokenAuthFilter(koboSyncService, settingsRegistry), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static class KoboTokenAuthFilter extends OncePerRequestFilter {
        private static final int MAX_FAILURES_PER_WINDOW = 30;

        private final KoboSyncService koboSyncService;
        private final SettingsRegistry settingsRegistry;
        private final Cache<String, AtomicInteger> failureCounts = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(5))
                .maximumSize(10_000)
                .build();

        KoboTokenAuthFilter(KoboSyncService koboSyncService, SettingsRegistry settingsRegistry) {
            this.koboSyncService = koboSyncService;
            this.settingsRegistry = settingsRegistry;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            if (!settingsRegistry.getBoolean("kobo.sync_enabled")) {
                writeJsonError(resp, HttpStatus.SERVICE_UNAVAILABLE, "Kobo sync is disabled");
                return;
            }
            String ip = req.getRemoteAddr() == null ? "unknown" : req.getRemoteAddr();
            AtomicInteger fails = failureCounts.getIfPresent(ip);
            if (fails != null && fails.get() >= MAX_FAILURES_PER_WINDOW) {
                writeJsonError(resp, HttpStatus.TOO_MANY_REQUESTS, "Too many invalid Kobo token attempts");
                return;
            }

            String token = extractToken(req.getRequestURI());
            KoboSyncService.KoboAuthResult result = koboSyncService.authenticateToken(token);
            if (result.error() == KoboSyncService.KoboAuthError.INVALID) {
                failureCounts.get(ip, k -> new AtomicInteger(0)).incrementAndGet();
                writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Invalid Kobo sync token");
                return;
            }
            if (result.error() == KoboSyncService.KoboAuthError.FORBIDDEN_REQUESTER
                    || result.error() == KoboSyncService.KoboAuthError.FORBIDDEN_PERMISSION) {
                writeJsonError(resp, HttpStatus.FORBIDDEN, "Account not permitted to use Kobo sync");
                return;
            }

            YolkPrincipal p = result.principal();
            List<SimpleGrantedAuthority> authorities = new ArrayList<>();
            authorities.add(new SimpleGrantedAuthority("ROLE_" + p.rolePreset().name()));
            if (p.isAdmin()) authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
            for (Permission perm : p.permissions()) {
                authorities.add(new SimpleGrantedAuthority("PERM_" + perm.name()));
            }
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(p, null, authorities)
            );
            req.setAttribute(ATTR_KOBO_SETTINGS, result.settings());
            req.setAttribute(ATTR_KOBO_TOKEN, token);
            chain.doFilter(req, resp);
        }

        private static String extractToken(String uri) {
            if (uri == null) return "";
            String prefix = "/api/kobo/";
            int idx = uri.indexOf(prefix);
            if (idx < 0) return "";
            String rest = uri.substring(idx + prefix.length());
            int slash = rest.indexOf('/');
            return slash < 0 ? rest : rest.substring(0, slash);
        }
    }

    private static void writeJsonError(HttpServletResponse resp, HttpStatus status, String msg) throws IOException {
        resp.setStatus(status.value());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.getWriter().write("{\"error\":\"" + msg.replace("\"", "'") + "\"}");
    }
}
