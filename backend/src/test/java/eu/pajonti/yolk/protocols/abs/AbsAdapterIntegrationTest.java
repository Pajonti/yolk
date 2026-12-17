package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.ContentRestrictionService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.users.UserService;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AbsAdapterIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase3-abs-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/CleanBook"));
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/ExplicitFlac"));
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
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired ContentRestrictionService restrictionService;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;
    @Autowired ObjectMapper objectMapper;

    @Test
    void supportsFullPlappaShelfPlayerFlowDirectAndHlsProgressSyncAndBlocksRequesterAndRestrictedContent() throws Exception {
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=10",
                "-metadata", "album=The Martian", "-metadata", "artist=Andy Weir",
                TEMP_ROOT.resolve("libraries/audiobooks/CleanBook/martian.mp3").toString());
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=520:duration=8",
                "-metadata", "album=Explicit Tale", "-metadata", "artist=Mature Author",
                TEMP_ROOT.resolve("libraries/audiobooks/ExplicitFlac/explicit.flac").toString());

        userService.createRootUser("absroot", "ABS Root", "abs@yolk.local", "AbsRootPass123!");
        var requester = userService.createUser("reqonly", "Requester", "req@yolk.local", "ReqPass123!", RolePreset.REQUESTER, null, "LOCAL", null, null);
        var kid = userService.createUser("kidlistener", "Kid", "kid@yolk.local", "KidPass123!", RolePreset.USER, null, "LOCAL", null, null);

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Audiobooks", "AUDIOBOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                null, null, null,
                List.of(new LibraryService.CreateRootInput(TEMP_ROOT.resolve("libraries/audiobooks").toString(), "AUDIOBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        var works = readDsl.selectFrom(Works.WORKS).fetch();
        assertThat(works).hasSize(2);
        String mp3WorkId = works.stream().filter(w -> w.getTitle().contains("Martian")).findFirst().orElseThrow().getId();
        String flacWorkId = works.stream().filter(w -> !w.getId().equals(mp3WorkId)).findFirst().orElseThrow().getId();

        // Mark FLAC work as explicit & restrict kid from explicit content
        writeDsl.update(Works.WORKS).set(Works.WORKS.EXPLICIT, 1).where(Works.WORKS.ID.eq(flacWorkId)).execute();
        restrictionService.replaceForUser(kid.id(), List.of(
                new ContentRestrictionService.RestrictionRule(
                        null,
                        ContentRestrictionService.RestrictionType.EXPLICIT,
                        ContentRestrictionService.RestrictionMode.EXCLUDE,
                        "true"
                )
        ));

        // 1. Public ping & status
        mockMvc.perform(get("/abs/ping"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        mockMvc.perform(get("/abs/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.app").value("audiobookshelf"));

        // 2. REQUESTER strictly blocked (403)
        mockMvc.perform(post("/abs/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + requester.username() + "\",\"password\":\"ReqPass123!\"}"))
                .andExpect(status().isForbidden());

        // 3. Kid login succeeds but CatalogSecurityScope hides explicit book!
        String kidLoginJson = mockMvc.perform(post("/abs/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"kidlistener\",\"password\":\"KidPass123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String kidToken = objectMapper.readTree(kidLoginJson).path("user").path("token").asText();

        mockMvc.perform(get("/abs/api/libraries/" + lib.id() + "/items")
                        .header("Authorization", "Bearer " + kidToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.results[0].id").value(mp3WorkId));

        // 4. Full Admin Plappa/ShelfPlayer flow: login -> libraries -> items -> Direct Play + HLS -> Sync reflected in Yolk DB!
        String loginJson = mockMvc.perform(post("/abs/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"absroot\",\"password\":\"AbsRootPass123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.type").value("admin"))
                .andReturn().getResponse().getContentAsString();
        String token = objectMapper.readTree(loginJson).path("user").path("token").asText();

        mockMvc.perform(get("/abs/api/libraries").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.libraries[0].mediaType").value("book"));

        // Direct Play MP3 via ABS play -> stream via ?token= with 206 Partial Content
        String directPlayJson = mockMvc.perform(post("/abs/api/items/" + mp3WorkId + "/play")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"supportedMimeTypes\":[\"audio/mpeg\"],\"deviceInfo\":{\"clientName\":\"Plappa\",\"osName\":\"iOS\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playMethod").value(0))
                .andReturn().getResponse().getContentAsString();
        JsonNode directSess = objectMapper.readTree(directPlayJson);
        String directSessionId = directSess.path("id").asText();
        String contentUrl = directSess.path("audioTracks").get(0).path("contentUrl").asText();
        assertThat(contentUrl).contains("?token=");

        mockMvc.perform(get(contentUrl).header("Range", "bytes=0-255"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Length", "256"));

        // Sync progress via /abs/api/session/{id}/sync -> immediately visible in Yolk's user_work_progress!
        mockMvc.perform(post("/abs/api/session/" + directSessionId + "/sync")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentTime\":5.5,\"timeListened\":6.0,\"duration\":10.0}"))
                .andExpect(status().isOk());

        var wp = readDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(mp3WorkId))
                .fetchOne();
        assertThat(wp).isNotNull();
        assertThat(wp.getProgressPercent()).isGreaterThan(50.0);

        // HLS Transcode FLAC via ABS play -> fetch .m3u8 with ?token=
        String hlsPlayJson = mockMvc.perform(post("/abs/api/items/" + flacWorkId + "/play")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"supportedMimeTypes\":[\"audio/mpeg\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playMethod").value(3))
                .andReturn().getResponse().getContentAsString();
        String hlsUrl = objectMapper.readTree(hlsPlayJson).path("audioTracks").get(0).path("contentUrl").asText();
        String m3u8 = mockMvc.perform(get(hlsUrl))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(m3u8).contains("#EXTM3U");

        // Logout revokes Bearer token
        mockMvc.perform(post("/abs/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/abs/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    private static String runCmd(String... args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("Command failed (" + code + "): " + out);
        return out;
    }
}
