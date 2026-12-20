package eu.pajonti.yolk.protocols.sharing;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Dedicated @Order(7) SecurityFilterChain for public Open RSS Feeds (/feed/**)
 * and Password-Protected Public Shares (/share/**).
 * Feature toggles (rss.open_feeds_enabled, shares.public_enabled), expiration, and
 * Argon2id password unlock cookies are enforced directly by the controllers/services.
 */
@Configuration
public class PublicSharingSecurityConfig {

    @Bean
    @Order(7)
    public SecurityFilterChain publicSharingSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/feed/**", "/share/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
