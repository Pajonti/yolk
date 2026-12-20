package eu.pajonti.yolk.protocols.koreader;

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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Dedicated @Order(3) SecurityFilterChain for KOReader Sync (/api/koreader/**).
 * Accepts official KOReader headers (x-auth-user + x-auth-key MD5) OR HTTP Basic Auth.
 */
@Configuration
public class KoReaderSecurityConfig {

    @Bean
    @Order(3)
    public SecurityFilterChain koreaderSecurityFilterChain(
            HttpSecurity http,
            ProtocolCredentialService credentialService,
            SettingsRegistry settingsRegistry
    ) throws Exception {
        http
                .securityMatcher("/api/koreader/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/koreader/users/create").permitAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) -> writeJsonError(resp, HttpStatus.UNAUTHORIZED, "KOReader auth required"))
                        .accessDeniedHandler((req, resp, e) -> writeJsonError(resp, HttpStatus.FORBIDDEN, "KOReader access denied"))
                )
                .addFilterBefore(new KoReaderAuthFilter(credentialService, settingsRegistry), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static class KoReaderAuthFilter extends OncePerRequestFilter {
        private final ProtocolCredentialService credentialService;
        private final SettingsRegistry settingsRegistry;

        KoReaderAuthFilter(ProtocolCredentialService credentialService, SettingsRegistry settingsRegistry) {
            this.credentialService = credentialService;
            this.settingsRegistry = settingsRegistry;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                throws ServletException, IOException {
            if (!settingsRegistry.getBoolean("koreader.sync_enabled")) {
                writeJsonError(resp, HttpStatus.SERVICE_UNAVAILABLE, "KOReader sync is disabled");
                return;
            }
            if (req.getRequestURI().endsWith("/users/create")) {
                chain.doFilter(req, resp);
                return;
            }

            ProtocolCredentialService.AuthOutcome outcome = null;
            String authUser = req.getHeader("x-auth-user");
            String authKey = req.getHeader("x-auth-key");
            String authHeader = req.getHeader("Authorization");

            if (authUser != null && authKey != null) {
                outcome = credentialService.authenticateKoReaderMd5(authUser, authKey);
            } else if (authHeader != null && authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    String decoded = new String(Base64.getDecoder().decode(authHeader.substring(6).trim()), StandardCharsets.UTF_8);
                    int sep = decoded.indexOf(':');
                    if (sep > 0) {
                        outcome = credentialService.authenticateBasic("KOREADER", decoded.substring(0, sep), decoded.substring(sep + 1));
                    }
                } catch (IllegalArgumentException ignored) {}
            }

            if (outcome == null || outcome.error() == ProtocolCredentialService.AuthError.INVALID) {
                writeJsonError(resp, HttpStatus.UNAUTHORIZED, "Invalid KOReader credentials");
                return;
            }
            if (outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_REQUESTER
                    || outcome.error() == ProtocolCredentialService.AuthError.FORBIDDEN_PERMISSION) {
                writeJsonError(resp, HttpStatus.FORBIDDEN, "Account not permitted to use KOReader sync");
                return;
            }

            YolkPrincipal p = outcome.principal();
            List<SimpleGrantedAuthority> authorities = new ArrayList<>();
            authorities.add(new SimpleGrantedAuthority("ROLE_" + p.rolePreset().name()));
            if (p.isAdmin()) authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
            for (Permission perm : p.permissions()) {
                authorities.add(new SimpleGrantedAuthority("PERM_" + perm.name()));
            }
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(p, null, authorities)
            );
            chain.doFilter(req, resp);
        }
    }

    private static void writeJsonError(HttpServletResponse resp, HttpStatus status, String msg) throws IOException {
        resp.setStatus(status.value());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.getWriter().write("{\"message\":\"" + msg.replace("\"", "'") + "\"}");
    }
}
