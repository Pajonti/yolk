package eu.pajonti.yolk.config;

import eu.pajonti.yolk.ops.SettingsRegistry;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class V006SchemaIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-v006-schema-");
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

    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired SettingsRegistry settingsRegistry;

    @Test
    void migratesAllPhase5TablesAuditColumnsAndSettingsCleanly() {
        List<String> tables = readDsl.resultQuery(
                "SELECT name FROM sqlite_master WHERE type='table'"
        ).fetchInto(String.class);

        assertThat(tables).contains(
                "conversion_jobs",
                "duplicate_book_keys",
                "duplicate_dismissals",
                "duplicate_resolutions",
                "migration_runs",
                "migration_provenance",
                "reading_goals",
                "search_events",
                "custom_field_defs",
                "work_custom_values"
        );

        List<String> auditCols = readDsl.resultQuery("PRAGMA table_info(audit_logs)")
                .fetch("name", String.class);
        assertThat(auditCols).contains("country_code", "country_name");

        assertThat(settingsRegistry.getBoolean("convert.enabled")).isTrue();
        assertThat(settingsRegistry.getInt("convert.max_concurrent")).isEqualTo(2);
        assertThat(settingsRegistry.getInt("organize.max_filename_bytes")).isEqualTo(214);
        assertThat(settingsRegistry.getBoolean("covers.smart_crop_enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("geoip.enabled")).isFalse();
    }
}
