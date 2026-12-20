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
class V005SchemaIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-v005-schema-");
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
    void migratesAllPhase4TablesColumnsAndSettingsCleanly() {
        List<String> tables = readDsl.resultQuery(
                "SELECT name FROM sqlite_master WHERE type='table'"
        ).fetchInto(String.class);

        assertThat(tables).contains(
                "kobo_user_settings",
                "kobo_span_maps",
                "kobo_snapshots",
                "kobo_synced_books",
                "shelf_archives",
                "protocol_credentials",
                "email_providers",
                "ereader_devices",
                "scheduled_auto_sends",
                "rss_feeds",
                "public_shares",
                "hardcover_user_settings",
                "hardcover_match_queue",
                "remote_auth_tokens"
        );

        assertThat(settingsRegistry.getBoolean("kobo.sync_enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("koreader.sync_enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("opds.enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("komga.enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("eink.lite_enabled")).isTrue();
        assertThat(settingsRegistry.publicSettings()).containsKeys(
                "kobo.sync_enabled", "koreader.sync_enabled", "opds.enabled", "komga.enabled", "eink.lite_enabled"
        );
    }
}
