package eu.pajonti.yolk.audio;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.ConsumptionSessions;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AudioStreamingAndHlsIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase3-audio-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/FlacBook"));
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/MultiTrackBook"));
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

    @Autowired MockMvc mockMvc;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired UserService userService;
    @Autowired SessionService sessionService;
    @Autowired ObjectMapper objectMapper;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    @Test
    void streamsFlacViaDynamicFfmpegHlsDirectPlayByteRangeMultiTrackStoredZipAndSyncLocal() throws Exception {
        // Generate real synthetic audio via ffmpeg (FLAC 10s + two MP3 tracks 6s each)
        Path flacFile = TEMP_ROOT.resolve("libraries/audiobooks/FlacBook/book.flac");
        runFfmpeg("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=10",
                "-metadata", "title=Solaris FLAC", "-metadata", "artist=Stanislaw Lem", flacFile.toString());

        Path mp3Track1 = TEMP_ROOT.resolve("libraries/audiobooks/MultiTrackBook/01_Part1.mp3");
        Path mp3Track2 = TEMP_ROOT.resolve("libraries/audiobooks/MultiTrackBook/02_Part2.mp3");
        runFfmpeg("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=6",
                "-metadata", "album=Hyperion Audio", "-metadata", "artist=Dan Simmons", "-metadata", "title=Chapter 1", mp3Track1.toString());
        runFfmpeg("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=520:duration=6",
                "-metadata", "album=Hyperion Audio", "-metadata", "artist=Dan Simmons", "-metadata", "title=Chapter 2", mp3Track2.toString());

        var admin = userService.createRootUser("audioadmin", "Audio Admin", "audio@yolk.local", "AudioPass123!");
        var adminRec = userService.findRecordById(admin.id()).orElseThrow();
        var sess = sessionService.createSession(adminRec, false, "127.0.0.1", "JUnit");
        Cookie cSess = new Cookie(SessionService.COOKIE_SESSION, sess.accessCookieValue());
        Cookie cCsrf = new Cookie(SessionService.COOKIE_CSRF, sess.csrfTokenValue());

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Audiobooks", "AUDIOBOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                null, null, null,
                List.of(new LibraryService.CreateRootInput(TEMP_ROOT.resolve("libraries/audiobooks").toString(), "AUDIOBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        var works = readDsl.selectFrom(Works.WORKS).fetch();
        assertThat(works).hasSize(2);
        String flacWorkId = works.stream().filter(w -> w.getTitle().contains("Solaris") || w.getTitle().contains("FlacBook")).findFirst().orElseThrow().getId();
        String mp3WorkId = works.stream().filter(w -> !w.getId().equals(flacWorkId)).findFirst().orElseThrow().getId();

        // 1. FLAC automatically negotiates HLS transcoding & serves real .m3u8 + .ts segments + dynamic seek!
        String flacPlayJson = mockMvc.perform(post("/api/v1/audio/play/work/" + flacWorkId)
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceName\":\"Chrome Test\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playMethod").value("HLS"))
                .andExpect(jsonPath("$.hlsPlaylistUrl").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        JsonNode flacNode = objectMapper.readTree(flacPlayJson);
        String hlsSessionId = flacNode.path("sessionId").asText();
        String playlistUrl = flacNode.path("hlsPlaylistUrl").asText();

        String m3u8 = mockMvc.perform(get(playlistUrl).cookie(cSess))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(m3u8).contains("#EXTM3U").contains("seg_00000.ts");

        byte[] tsBytes = mockMvc.perform(get("/api/v1/audio/hls/" + hlsSessionId + "/seg_00000.ts").cookie(cSess))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(tsBytes.length).isGreaterThan(500);
        assertThat(tsBytes[0]).isEqualTo((byte) 0x47); // MPEG-TS sync byte 0x47!

        // Dynamic HLS seek to 4s
        mockMvc.perform(post("/api/v1/audio/hls/" + hlsSessionId + "/seek").param("seconds", "4")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startTimeSeconds").value(4.0));

        // Sync progress + close session -> records ConsumptionSession
        mockMvc.perform(post("/api/v1/audio/sessions/" + hlsSessionId + "/sync")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentTimeSeconds\":5.0,\"timeListenedSeconds\":6.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.persisted").value(true));

        mockMvc.perform(post("/api/v1/audio/sessions/" + hlsSessionId + "/close")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isNoContent());
        assertThat(readDsl.selectCount().from(ConsumptionSessions.CONSUMPTION_SESSIONS).fetchOneInto(Integer.class)).isEqualTo(1);

        // 2. Multi-track MP3 negotiates DIRECT Play, serves 206 Partial Content Byte-Range & STORED multi-track ZIP!
        String mp3PlayJson = mockMvc.perform(post("/api/v1/audio/play/work/" + mp3WorkId)
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"supportedMimeTypes\":[\"audio/mpeg\",\"audio/mp4\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playMethod").value("DIRECT"))
                .andExpect(jsonPath("$.tracks.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        String track0Url = objectMapper.readTree(mp3PlayJson).path("tracks").get(0).path("streamUrl").asText();

        mockMvc.perform(get(track0Url).header("Range", "bytes=0-1023").cookie(cSess))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Content-Length", "1024"));

        byte[] zipBytes = mockMvc.perform(get("/api/v1/audio/download/work/" + mp3WorkId).cookie(cSess))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andReturn().getResponse().getContentAsByteArray();
        int zipCount = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                zipCount++;
                assertThat(e.getMethod()).isEqualTo(ZipEntry.STORED);
            }
        }
        assertThat(zipCount).isEqualTo(2);

        // 3. Audio Bookmark + Offline sync-local reconciliation (ignores stale timestamp)
        mockMvc.perform(post("/api/v1/audio/works/" + mp3WorkId + "/bookmarks")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"timeSeconds\":3.5,\"title\":\"Key quote\",\"color\":\"emerald\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.timeSeconds").value(3.5));

        String futureTs = Instant.now().plusSeconds(60).toString();
        String oldTs = "2020-01-01T00:00:00Z";
        mockMvc.perform(post("/api/v1/audio/sessions/sync-local")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"itemType\":\"WORK\",\"workId\":\"" + mp3WorkId + "\",\"currentTimeSeconds\":8.0,\"durationSeconds\":12.0,\"timeListenedSeconds\":8.0,\"updatedAt\":\"" + futureTs + "\"},"
                                + "{\"itemType\":\"WORK\",\"workId\":\"" + mp3WorkId + "\",\"currentTimeSeconds\":1.0,\"durationSeconds\":12.0,\"timeListenedSeconds\":1.0,\"updatedAt\":\"" + oldTs + "\"}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.synced").value(1))
                .andExpect(jsonPath("$.skippedStale").value(1));

        Double savedPct = readDsl.select(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT)
                .from(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(mp3WorkId))
                .fetchOneInto(Double.class);
        assertThat(savedPct).isGreaterThan(60.0);
    }

    private static void runFfmpeg(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).withFailMessage("ffmpeg failed: %s", out).isZero();
    }
}
