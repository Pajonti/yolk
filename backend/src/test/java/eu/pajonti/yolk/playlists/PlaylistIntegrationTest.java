package eu.pajonti.yolk.playlists;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.*;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class PlaylistIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase3-playlists-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/audiobooks/DuneAudio"));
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
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired ObjectMapper objectMapper;

    @Test
    void mixesAudiobookAndPodcastEpisodeReordersAndConvertsShelfToPlaylist() throws Exception {
        Path mp3 = TEMP_ROOT.resolve("libraries/audiobooks/DuneAudio/dune.mp3");
        Process p = new ProcessBuilder("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=10",
                "-metadata", "album=Dune Audiobook", "-metadata", "artist=Frank Herbert", mp3.toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).withFailMessage(out).isZero();

        var admin = userService.createRootUser("pladmin", "Playlist Admin", "pl@yolk.local", "PlPass123!");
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

        String workId = readDsl.select(Works.WORKS.ID).from(Works.WORKS).fetchOneInto(String.class);
        assertThat(workId).isNotBlank();

        // Seed a podcast + downloaded episode directly to test polymorphic playlist mixing
        String now = Instant.now().toString();
        String podId = UUID.randomUUID().toString();
        String epId = UUID.randomUUID().toString();
        writeDsl.insertInto(Podcasts.PODCASTS)
                .set(Podcasts.PODCASTS.ID, podId)
                .set(Podcasts.PODCASTS.LIBRARY_ID, lib.id())
                .set(Podcasts.PODCASTS.REL_PATH, "pod")
                .set(Podcasts.PODCASTS.TITLE, "Sci-Fi Weekly")
                .set(Podcasts.PODCASTS.SORT_TITLE, "sci fi weekly")
                .set(Podcasts.PODCASTS.FEED_URL, "https://example.invalid/feed.xml")
                .set(Podcasts.PODCASTS.ADDED_AT, now)
                .set(Podcasts.PODCASTS.UPDATED_AT, now)
                .execute();
        writeDsl.insertInto(PodcastEpisodes.PODCAST_EPISODES)
                .set(PodcastEpisodes.PODCAST_EPISODES.ID, epId)
                .set(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID, podId)
                .set(PodcastEpisodes.PODCAST_EPISODES.GUID, "ep-1")
                .set(PodcastEpisodes.PODCAST_EPISODES.TITLE, "Episode 1: Arrakis")
                .set(PodcastEpisodes.PODCAST_EPISODES.DURATION_SECONDS, 15.0)
                .set(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED, 1)
                .set(PodcastEpisodes.PODCAST_EPISODES.ADDED_AT, now)
                .set(PodcastEpisodes.PODCAST_EPISODES.UPDATED_AT, now)
                .execute();

        // 1. Create polymorphic playlist mixing WORK + PODCAST_EPISODE
        String createdJson = mockMvc.perform(post("/api/v1/playlists")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Roadtrip Mix",
                                  "description": "Audiobook + podcast",
                                  "items": [
                                    {"itemType": "WORK", "itemId": "%s"},
                                    {"itemType": "PODCAST_EPISODE", "itemId": "%s"}
                                  ]
                                }
                                """.formatted(workId, epId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.itemCount").value(2))
                .andExpect(jsonPath("$.items[0].itemType").value("WORK"))
                .andExpect(jsonPath("$.items[1].itemType").value("PODCAST_EPISODE"))
                .andReturn().getResponse().getContentAsString();

        JsonNode pl = objectMapper.readTree(createdJson);
        String plId = pl.path("id").asText();
        String item0Id = pl.path("items").get(0).path("id").asText();
        String item1Id = pl.path("items").get(1).path("id").asText();
        assertThat(pl.path("totalDurationSeconds").asDouble()).isGreaterThan(20.0);

        // 2. Manual reorder (put podcast episode first)
        mockMvc.perform(put("/api/v1/playlists/" + plId + "/order")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"playlistItemIds\":[\"" + item1Id + "\",\"" + item0Id + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].itemType").value("PODCAST_EPISODE"))
                .andExpect(jsonPath("$.items[1].itemType").value("WORK"));

        // 3. 1-click Shelf -> Playlist conversion
        String shelfId = UUID.randomUUID().toString();
        writeDsl.insertInto(Shelves.SHELVES)
                .set(Shelves.SHELVES.ID, shelfId)
                .set(Shelves.SHELVES.UUID, UUID.randomUUID().toString())
                .set(Shelves.SHELVES.USER_ID, admin.id())
                .set(Shelves.SHELVES.NAME, "Sci-Fi Listening Shelf")
                .set(Shelves.SHELVES.CREATED_AT, now)
                .set(Shelves.SHELVES.UPDATED_AT, now)
                .execute();
        writeDsl.insertInto(ShelfItems.SHELF_ITEMS)
                .set(ShelfItems.SHELF_ITEMS.SHELF_ID, shelfId)
                .set(ShelfItems.SHELF_ITEMS.WORK_ID, workId)
                .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, 0)
                .set(ShelfItems.SHELF_ITEMS.ADDED_AT, now)
                .execute();

        mockMvc.perform(post("/api/v1/playlists/from-shelf/" + shelfId)
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Sci-Fi Listening Shelf"))
                .andExpect(jsonPath("$.itemCount").value(1))
                .andExpect(jsonPath("$.items[0].itemId").value(workId));
    }
}
