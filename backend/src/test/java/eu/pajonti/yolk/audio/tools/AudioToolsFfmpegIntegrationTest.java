package eu.pajonti.yolk.audio.tools;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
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

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AudioToolsFfmpegIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase3-tools-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/Foundation"));
            Files.createDirectories(TEMP_ROOT.resolve("downloads"));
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

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired SessionService sessionService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired CoverStorageService coverStorage;
    @Autowired AudioToolsService audioToolsService;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;
    @Autowired ObjectMapper objectMapper;

    @Test
    void mergesThreeMp3IntoChapteredM4bWithCoverVerifiesHardlinkSafeEmbedAndAudnexusLookup() throws Exception {
        // Synthesize 3 MP3 tracks; hardlink track 1 from /downloads to verify ADR-03 SAFE_COPY_ON_WRITE!
        Path seedMp3 = TEMP_ROOT.resolve("downloads/seed-01.mp3");
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
                "-metadata", "album=Foundation", "-metadata", "artist=Isaac Asimov", seedMp3.toString());

        Path bookDir = TEMP_ROOT.resolve("libraries/audiobooks/Foundation");
        Path tr1 = bookDir.resolve("01 - Psychohistorians.mp3");
        Path tr2 = bookDir.resolve("02 - Encyclopedists.mp3");
        Path tr3 = bookDir.resolve("03 - Mayors.mp3");
        Files.createLink(tr1, seedMp3);
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=520:duration=4",
                "-metadata", "album=Foundation", "-metadata", "artist=Isaac Asimov", tr2.toString());
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=600:duration=4",
                "-metadata", "album=Foundation", "-metadata", "artist=Isaac Asimov", tr3.toString());

        Long seedInodeBefore = HardlinkSafeWriter.readInode(seedMp3);
        byte[] seedBytesBefore = Files.readAllBytes(seedMp3);
        assertThat(HardlinkSafeWriter.linkCount(tr1)).isEqualTo(2);

        var admin = userService.createRootUser("toolsadmin", "Tools Admin", "tools@yolk.local", "ToolsPass123!");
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

        var work = readDsl.selectFrom(Works.WORKS).fetchOne();
        assertThat(work).isNotNull();
        String workId = work.getId();

        // Store an audio cover image
        BufferedImage img = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(40, 120, 200));
        g.fillRect(0, 0, 300, 300);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        coverStorage.storeCoverBytes(workId, CoverStorageService.CoverSlot.AUDIO, baos.toByteArray());

        // Update work description so embed writes rich metadata
        writeDsl.update(Works.WORKS)
                .set(Works.WORKS.DESCRIPTION, "Galactic Empire saga")
                .where(Works.WORKS.ID.eq(workId))
                .execute();

        // 1. Chapter Editor: lock chapter 0, shift unlocked chapters by +0.5s, bulk rename
        mockMvc.perform(put("/api/v1/audio/works/" + workId + "/chapters")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chapters": [
                                    {"startFormatted": "00:00:00", "endFormatted": "00:00:04", "title": "Locked Intro", "locked": true},
                                    {"startFormatted": "00:00:04", "endFormatted": "00:00:08", "title": "Part Two", "locked": false},
                                    {"startFormatted": "00:00:08", "endFormatted": "00:00:12", "title": "Part Three", "locked": false}
                                  ],
                                  "shiftSeconds": 0.5
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chapters[0].start").value(0.0))
                .andExpect(jsonPath("$.chapters[0].locked").value(true))
                .andExpect(jsonPath("$.chapters[1].start").value(4.5));

        // 2. Audnexus Chapter Lookup (mock HTTP server, tests removeAudibleBranding + APPLY_ALL)
        HttpServer audnexusMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        audnexusMock.createContext("/books/B002V1B2T2/chapters", exchange -> {
            byte[] payload = """
                    {
                      "asin": "B002V1B2T2",
                      "chapters": [
                        {"title": "Opening Credits", "startOffsetMs": 0, "lengthMs": 500},
                        {"title": "Part I: The Psychohistorians", "startOffsetMs": 0, "lengthMs": 4000},
                        {"title": "Part II: The Encyclopedists", "startOffsetMs": 4000, "lengthMs": 4000},
                        {"title": "Part III: The Mayors", "startOffsetMs": 8000, "lengthMs": 4000},
                        {"title": "End Credits", "startOffsetMs": 12000, "lengthMs": 500}
                      ]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        audnexusMock.start();
        try {
            audioToolsService.setAudnexusBaseUrlForTest("http://127.0.0.1:" + audnexusMock.getAddress().getPort());
            mockMvc.perform(post("/api/v1/audio/works/" + workId + "/chapters/lookup")
                            .cookie(cSess, cCsrf)
                            .header("X-CSRF-Token", sess.csrfTokenValue())
                            .header("X-Requested-With", "yolk-ui")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"asin\":\"B002V1B2T2\",\"region\":\"us\",\"removeAudibleBranding\":true,\"applyMode\":\"APPLY_ALL\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(true))
                    .andExpect(jsonPath("$.chapters.length()").value(3))
                    .andExpect(jsonPath("$.chapters[0].title").value("Part I: The Psychohistorians"));
        } finally {
            audnexusMock.stop(0);
        }

        // 3. Embed preview & execution: verifies ADR-03 SAFE_COPY_ON_WRITE preserves /downloads seed inode!
        mockMvc.perform(get("/api/v1/audio/works/" + workId + "/embed/preview").cookie(cSess))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storagePolicy").value("SAFE_COPY_ON_WRITE"))
                .andExpect(jsonPath("$.hardlinkedTrackCount").value(1))
                .andExpect(jsonPath("$.hasCover").value(true));

        mockMvc.perform(post("/api/v1/audio/works/" + workId + "/embed")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"embedCover\":true,\"embedChapters\":true,\"createBackup\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filesProcessed").value(3))
                .andExpect(jsonPath("$.hardlinksBrokenSafely").value(1))
                .andExpect(jsonPath("$.coverEmbedded").value(true));

        // Seed file in /downloads MUST retain its exact original inode & bytes!
        assertThat(HardlinkSafeWriter.readInode(seedMp3)).isEqualTo(seedInodeBefore);
        assertThat(Files.readAllBytes(seedMp3)).isEqualTo(seedBytesBefore);
        assertThat(HardlinkSafeWriter.readInode(tr1)).isNotEqualTo(seedInodeBefore);

        // 4. M4B Merger: merges 3 MP3 tracks -> 1 chaptered M4B with cover + tags, verified via ffprobe!
        String mergeJson = mockMvc.perform(post("/api/v1/audio/works/" + workId + "/merge-m4b")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preset\":\"aac_64k\",\"channels\":1,\"embedCover\":true,\"embedChapters\":true,\"backupOriginals\":true,\"deleteOriginals\":true,\"async\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.outputFileName").value("Foundation.m4b"))
                .andExpect(jsonPath("$.chaptersEmbedded").value(3))
                .andReturn().getResponse().getContentAsString();

        JsonNode mergeRes = objectMapper.readTree(mergeJson);
        assertThat(mergeRes.path("backupDir").asText()).isNotBlank();
        assertThat(Files.isDirectory(Path.of(mergeRes.path("backupDir").asText()))).isTrue();

        Path m4bPath = bookDir.resolve("Foundation.m4b");
        assertThat(Files.isRegularFile(m4bPath)).isTrue();
        assertThat(Files.exists(tr1)).isFalse();

        // Verify real M4B via ffprobe
        String probeOut = runCmd("ffprobe", "-v", "quiet", "-print_format", "json",
                "-show_format", "-show_streams", "-show_chapters", m4bPath.toString());
        JsonNode probe = objectMapper.readTree(probeOut);
        assertThat(probe.path("chapters").size()).isEqualTo(3);
        assertThat(probe.path("chapters").get(0).path("tags").path("title").asText()).isEqualTo("Part I: The Psychohistorians");
        assertThat(probe.path("format").path("tags").path("album").asText()).isEqualTo("Foundation");

        boolean hasAudio = false;
        boolean hasCoverPic = false;
        for (JsonNode st : probe.path("streams")) {
            if ("audio".equals(st.path("codec_type").asText())) hasAudio = true;
            if ("video".equals(st.path("codec_type").asText()) && st.path("disposition").path("attached_pic").asInt() == 1) {
                hasCoverPic = true;
            }
        }
        assertThat(hasAudio).isTrue();
        assertThat(hasCoverPic).isTrue();

        var updatedMf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .fetchOne();
        assertThat(updatedMf).isNotNull();
        assertThat(updatedMf.getFileType()).isEqualTo("M4B");
        assertThat(updatedMf.getIsFolderBased()).isEqualTo(0);
        assertThat(updatedMf.getChapterCount()).isEqualTo(3);
    }

    private static String runCmd(String... args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("Command failed (" + code + "): " + out);
        return out;
    }
}
