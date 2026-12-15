package eu.pajonti.yolk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

@ConfigurationProperties(prefix = "yolk")
public record YolkProperties(
        String version,
        String configDir,
        String librariesDir,
        String ingestDir,
        String downloadsDir,
        StorageMode storageMode,
        AuthProperties auth,
        SqliteProperties sqlite,
        SsrfProperties ssrf,
        BackupProperties backup,
        LogProperties logs
) {
    public enum StorageMode {
        LOCAL,
        NETWORK
    }

    public enum AuthMode {
        ENABLED,
        LOCAL_ONLY,
        PROXY,
        DISABLED;

        public static AuthMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return ENABLED;
            }
            return switch (raw.trim().toLowerCase().replace('_', '-')) {
                case "enabled" -> ENABLED;
                case "local-only" -> LOCAL_ONLY;
                case "proxy" -> PROXY;
                case "disabled" -> DISABLED;
                default -> throw new IllegalArgumentException("Unsupported YOLK_AUTH_MODE: " + raw);
            };
        }
    }

    public Path configPath() {
        return Path.of(configDir).toAbsolutePath().normalize();
    }

    public Path databasePath() {
        return configPath().resolve("yolk.db");
    }

    public Path backupsPath() {
        return configPath().resolve("backups");
    }

    public record AuthProperties(
            String mode,
            String trustedProxies,
            String allowedHosts,
            boolean forceDisableOidc,
            int sessionShortHours,
            int sessionRememberDays,
            int refreshGraceMinutes,
            boolean cookieSecure,
            String proxyHeaderUser,
            String proxyHeaderEmail,
            String proxyHeaderName,
            String proxyHeaderGroups,
            String proxyAdminGroup,
            boolean proxyAutoCreateUsers
    ) {
        public AuthMode authMode() {
            return AuthMode.parse(mode);
        }

        public List<String> trustedProxyList() {
            return splitCsv(trustedProxies);
        }

        public List<String> allowedHostList() {
            return splitCsv(allowedHosts);
        }
    }

    public record SqliteProperties(
            int readPoolSize,
            int busyTimeoutMs,
            int cacheSizeKb,
            long mmapSizeBytes
    ) {}

    public record SsrfProperties(
            boolean allowLinkLocalServices,
            boolean oidcAllowUnsafeHosts
    ) {}

    public record BackupProperties(
            int retentionCount,
            String cron
    ) {}

    public record LogProperties(
            int ringBufferSize,
            int retentionDays
    ) {}

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
