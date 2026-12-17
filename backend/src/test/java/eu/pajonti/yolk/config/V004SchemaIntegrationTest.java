package eu.pajonti.yolk.config;

import eu.pajonti.yolk.jooq.tables.*;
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

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class V004SchemaIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-v004-schema-");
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
        r.add("yolk.cache-dir", () -> TEMP_ROOT.resolve("cache").toString());
    }

    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired SettingsRegistry settingsRegistry;

    @Test
    void v004TablesAndPhase3SettingsAreInitialized() {
        assertThat(readDsl.selectCount().from(Podcasts.PODCASTS).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(PodcastEpisodes.PODCAST_EPISODES).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(Playlists.PLAYLISTS).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(PlaylistItems.PLAYLIST_ITEMS).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(UserEpisodeProgress.USER_EPISODE_PROGRESS).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(PlaybackSessions.PLAYBACK_SESSIONS).fetchOneInto(Integer.class)).isZero();
        assertThat(readDsl.selectCount().from(AbsTokens.ABS_TOKENS).fetchOneInto(Integer.class)).isZero();

        assertThat(settingsRegistry.getInt("audio.hls_segment_seconds")).isEqualTo(6);
        assertThat(settingsRegistry.getInt("audio.transcode_bitrate_kbps")).isEqualTo(128);
        assertThat(settingsRegistry.getInt("audio.max_concurrent_ffmpeg_jobs")).isEqualTo(2);
        assertThat(settingsRegistry.getBoolean("abs.adapter_enabled")).isTrue();
        assertThat(settingsRegistry.publicSettings()).containsEntry("abs.adapter_enabled", true);
    }
}
