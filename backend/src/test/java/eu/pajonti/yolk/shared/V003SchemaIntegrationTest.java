package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.jooq.tables.DelayProfiles;
import eu.pajonti.yolk.jooq.tables.MetadataProfiles;
import eu.pajonti.yolk.jooq.tables.QualityProfiles;
import eu.pajonti.yolk.ops.SettingsRegistry;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class V003SchemaIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    @Qualifier("readDsl")
    private DSLContext readDsl;

    @Autowired
    private SettingsRegistry settingsRegistry;

    @Test
    void migratesV003SeedsDefaultProfilesAndExposesPhase2PublicSettings() {
        assertThat(readDsl.selectCount().from(QualityProfiles.QUALITY_PROFILES).fetchOne(0, Long.class)).isEqualTo(3L);
        assertThat(readDsl.selectCount().from(MetadataProfiles.METADATA_PROFILES).fetchOne(0, Long.class)).isEqualTo(1L);
        assertThat(readDsl.selectCount().from(DelayProfiles.DELAY_PROFILES).fetchOne(0, Long.class)).isEqualTo(1L);

        assertThat(settingsRegistry.getBoolean("acquisition.enabled")).isTrue();
        assertThat(settingsRegistry.getBoolean("acquisition.auto_grab_enabled")).isFalse();
        assertThat(settingsRegistry.getBoolean("requests.enabled")).isTrue();
        assertThat(settingsRegistry.publicSettings()).containsKeys("acquisition.enabled", "requests.enabled");
    }
}
