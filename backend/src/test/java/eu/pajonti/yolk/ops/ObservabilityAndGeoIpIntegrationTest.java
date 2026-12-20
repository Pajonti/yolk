package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ObservabilityAndGeoIpIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-obs-test-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> TEMP_ROOT.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> TEMP_ROOT.resolve("libraries").toString());
        r.add("yolk.ingest-dir", () -> TEMP_ROOT.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> TEMP_ROOT.resolve("downloads").toString());
    }

    @Autowired UserService userService;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired GeoIpService geoIpService;
    @Autowired AuditService auditService;
    @Autowired MeterRegistry meterRegistry;
    @Autowired CacheMaintenanceController cacheController;

    @BeforeAll
    void setup() {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
    }

    @Test
    void geoIpIsOptInDisabledByDefaultAndResolvesLocalCsvRangesWhenEnabled() throws Exception {
        // Disabled by default -> returns empty
        assertThat(settingsRegistry.getBoolean("geoip.enabled")).isFalse();
        assertThat(geoIpService.lookup("8.8.8.8")).isEmpty();

        // Write a tiny DB-IP Lite + CIDR local CSV
        Path csv = TEMP_ROOT.resolve("config/geoip/test-dbip.csv");
        Files.createDirectories(csv.getParent());
        Files.writeString(csv, """
                # DB-IP Lite & CIDR sample
                8.8.8.0,8.8.8.255,US,United States
                2.0.0.0/16,FR,France
                """);

        settingsRegistry.updateBatch(Map.of(
                "geoip.enabled", "true",
                "geoip.local_db_path", csv.toString()
        ), "admin");
        geoIpService.clearCache();

        var us = geoIpService.lookup("8.8.8.8");
        assertThat(us).isPresent();
        assertThat(us.get().countryCode()).isEqualTo("US");

        var fr = geoIpService.lookup("2.0.42.10");
        assertThat(fr).isPresent();
        assertThat(fr.get().countryCode()).isEqualTo("FR");
        assertThat(fr.get().countryName()).isEqualTo("France");

        // Private/loopback never resolved
        assertThat(geoIpService.lookup("127.0.0.1")).isEmpty();
        assertThat(geoIpService.lookup("192.168.1.5")).isEmpty();

        // AuditService persists country_code and country_name
        auditService.recordAnonymous(AuditAction.LOGIN_FAILED, "WARN", "attacker", "2.0.42.10", "JUnit", Map.of());
        var logs = auditService.search("LOGIN_FAILED", null, null, 10, 0);
        assertThat(logs.items()).anySatisfy(e -> {
            assertThat(e.ipAddress()).isEqualTo("2.0.42.10");
            assertThat(e.countryCode()).isEqualTo("FR");
            assertThat(e.countryName()).isEqualTo("France");
        });

        settingsRegistry.updateBatch(Map.of("geoip.enabled", "false"), "admin");
    }

    @Test
    void exposesYolkPrometheusGaugesAndPurgesCachesSelectively() throws Exception {
        assertThat(meterRegistry.find("yolk_works_total").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_media_files_bytes_total").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_users_total").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_users_total").gauge().value()).isGreaterThanOrEqualTo(1.0);
        assertThat(meterRegistry.find("yolk_active_sessions").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_duplicates_groups_open").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_drop_pending").gauge()).isNotNull();
        assertThat(meterRegistry.find("yolk_conversion_jobs_total").tag("status", "COMPLETED").gauge()).isNotNull();

        // Populate dummy kepub & hls cache files and verify selective purge
        Path kepubFile = TEMP_ROOT.resolve("config/cache/kepub/sample.kepub.epub");
        Path hlsFile = TEMP_ROOT.resolve("config/cache/hls/seg0.ts");
        Files.createDirectories(kepubFile.getParent());
        Files.createDirectories(hlsFile.getParent());
        Files.writeString(kepubFile, "KEPUB_CACHED_BYTES");
        Files.writeString(hlsFile, "HLS_SEGMENT_BYTES");

        var adminPrincipal = userService.toPrincipal(
                userService.findRecordByUsername("admin").orElseThrow(),
                "s-obs",
                eu.pajonti.yolk.security.YolkPrincipal.AuthSource.COOKIE
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminPrincipal, null, List.of())
        );
        try {
            var before = cacheController.listCaches();
            assertThat(before).anySatisfy(b -> {
                assertThat(b.key()).isEqualTo("kepub");
                assertThat(b.itemCount()).isEqualTo(1);
            });

            var purged = cacheController.purge(
                    new CacheMaintenanceController.PurgeCachesRequest(List.of("kepub")),
                    new MockHttpServletRequest()
            );
            assertThat(purged.purgedCategories()).containsExactly("kepub");
            assertThat(purged.itemsRemoved()).isEqualTo(1);
            assertThat(Files.exists(kepubFile)).isFalse();
            // HLS cache untouched by selective kepub purge!
            assertThat(Files.exists(hlsFile)).isTrue();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
