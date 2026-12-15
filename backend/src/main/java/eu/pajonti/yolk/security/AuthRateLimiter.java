package eu.pajonti.yolk.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sliding window rate limiter for login (per IP + per username) and refresh endpoints.
 */
@Component
public class AuthRateLimiter {

    private static final int MAX_LOGIN_FAILURES = 5;
    private static final int MAX_REFRESH_FAILURES = 15;

    private final Cache<String, AtomicInteger> loginIpFailures = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumSize(10_000)
            .build();

    private final Cache<String, AtomicInteger> loginUserFailures = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumSize(10_000)
            .build();

    private final Cache<String, AtomicInteger> refreshIpFailures = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumSize(10_000)
            .build();

    public boolean isLoginBlocked(String ip, String username) {
        if (count(loginIpFailures, safeKey(ip)) >= MAX_LOGIN_FAILURES) {
            return true;
        }
        return username != null && count(loginUserFailures, safeKey(username)) >= MAX_LOGIN_FAILURES;
    }

    public void recordLoginFailure(String ip, String username) {
        increment(loginIpFailures, safeKey(ip));
        if (username != null && !username.isBlank()) {
            increment(loginUserFailures, safeKey(username));
        }
    }

    public void resetLogin(String ip, String username) {
        loginIpFailures.invalidate(safeKey(ip));
        if (username != null && !username.isBlank()) {
            loginUserFailures.invalidate(safeKey(username));
        }
    }

    public boolean isRefreshBlocked(String ip) {
        return count(refreshIpFailures, safeKey(ip)) >= MAX_REFRESH_FAILURES;
    }

    public void recordRefreshFailure(String ip) {
        increment(refreshIpFailures, safeKey(ip));
    }

    public void clearAll() {
        loginIpFailures.invalidateAll();
        loginUserFailures.invalidateAll();
        refreshIpFailures.invalidateAll();
    }

    private int count(Cache<String, AtomicInteger> cache, String key) {
        AtomicInteger c = cache.getIfPresent(key);
        return c == null ? 0 : c.get();
    }

    private void increment(Cache<String, AtomicInteger> cache, String key) {
        cache.get(key, k -> new AtomicInteger(0)).incrementAndGet();
    }

    private String safeKey(String raw) {
        return raw == null ? "unknown" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
