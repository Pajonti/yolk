package eu.pajonti.yolk.podcasts;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.jooq.tables.NotificationDeliveries;
import eu.pajonti.yolk.jooq.tables.PodcastEpisodes;
import eu.pajonti.yolk.jooq.tables.Podcasts;
import eu.pajonti.yolk.notifications.NotificationOutboxService;
import eu.pajonti.yolk.ops.SettingsRegistry;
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

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class PodcastManagerIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase3-podcasts-");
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
    @Autowired PodcastService podcastService;
    @Autowired ItunesDirectoryClient itunesClient;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired NotificationOutboxService notificationOutbox;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired ObjectMapper objectMapper;

    @Test
    void subscribesDownloadsWithFfmpegTaggingEnforcesRollingRetentionOpmlAndCircuitBreaker() throws Exception {
        podcastService.setAllowLoopbackFeedsForTest(true);

        // Synthesize 2 real MP3 enclosures + a real JPEG cover
        Path mp3Ep1 = TEMP_ROOT.resolve("ep1.mp3");
        Path mp3Ep2 = TEMP_ROOT.resolve("ep2.mp3");
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=4", mp3Ep1.toString());
        runCmd("ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=580:duration=5", mp3Ep2.toString());
        byte[] ep1Bytes = Files.readAllBytes(mp3Ep1);
        byte[] ep2Bytes = Files.readAllBytes(mp3Ep2);

        BufferedImage img = new BufferedImage(250, 250, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(220, 80, 60));
        g.fillRect(0, 0, 250, 250);
        g.dispose();
        ByteArrayOutputStream imgOut = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", imgOut);
        byte[] coverBytes = imgOut.toByteArray();

        AtomicBoolean feedBroken = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/feed.xml", ex -> {
            if (feedBroken.get()) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            String rss = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:psc="http://podlove.org/simple-chapters">
                      <channel>
                        <title>Yolk Science Cast</title>
                        <itunes:author>Dr. Ada Lovelace</itunes:author>
                        <description>Exploring quantum &amp; space systems</description>
                        <language>fr</language>
                        <itunes:image href="%s/cover.jpg" />
                        <itunes:category text="Science" />
                        <item>
                          <guid>ep-002</guid>
                          <title>Episode 2: Fusion</title>
                          <description>Clean fusion energy</description>
                          <pubDate>Tue, 16 Dec 2026 10:00:00 GMT</pubDate>
                          <itunes:duration>00:00:05</itunes:duration>
                          <enclosure url="%s/ep2.mp3" length="%d" type="audio/mpeg" />
                          <psc:chapters version="1.2">
                            <psc:chapter start="00:00:00" title="Intro" />
                            <psc:chapter start="00:00:02" title="Reactor Core" />
                          </psc:chapters>
                        </item>
                        <item>
                          <guid>ep-001</guid>
                          <title>Episode 1: Orbits</title>
                          <description>Orbital mechanics</description>
                          <pubDate>Mon, 15 Dec 2026 10:00:00 GMT</pubDate>
                          <itunes:duration>00:00:04</itunes:duration>
                          <enclosure url="%s/ep1.mp3" length="%d" type="audio/mpeg" />
                        </item>
                      </channel>
                    </rss>
                    """.formatted(baseUrl, baseUrl, ep2Bytes.length, baseUrl, ep1Bytes.length);
            byte[] b = rss.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/rss+xml; charset=utf-8");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/cover.jpg", ex -> {
            ex.getResponseHeaders().set("Content-Type", "image/jpeg");
            ex.sendResponseHeaders(200, coverBytes.length);
            ex.getResponseBody().write(coverBytes);
            ex.close();
        });
        server.createContext("/ep1.mp3", ex -> {
            ex.getResponseHeaders().set("Content-Type", "audio/mpeg");
            ex.sendResponseHeaders(200, ep1Bytes.length);
            ex.getResponseBody().write(ep1Bytes);
            ex.close();
        });
        server.createContext("/ep2.mp3", ex -> {
            ex.getResponseHeaders().set("Content-Type", "audio/mpeg");
            ex.sendResponseHeaders(200, ep2Bytes.length);
            ex.getResponseBody().write(ep2Bytes);
            ex.close();
        });
        server.createContext("/search", ex -> {
            String json = """
                    {"resultCount":1,"results":[{"collectionId":998877,"collectionName":"Yolk Science Cast","artistName":"Dr. Ada Lovelace","feedUrl":"%s/feed.xml","artworkUrl600":"%s/cover.jpg","primaryGenreName":"Science","genres":["Science"],"trackCount":2}]}
                    """.formatted(baseUrl, baseUrl);
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();

        try {
            itunesClient.setBaseUrlForTest(baseUrl);

            var admin = userService.createRootUser("podadmin", "Pod Admin", "pod@yolk.local", "PodPass123!");
            var adminRec = userService.findRecordById(admin.id()).orElseThrow();
            var sess = sessionService.createSession(adminRec, false, "127.0.0.1", "JUnit");
            Cookie cSess = new Cookie(SessionService.COOKIE_SESSION, sess.accessCookieValue());
            Cookie cCsrf = new Cookie(SessionService.COOKIE_CSRF, sess.csrfTokenValue());

            // 1. iTunes search across 31 regions before subscribing -> alreadyInLibrary=false
            mockMvc.perform(get("/api/v1/podcasts/regions").cookie(cSess))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(31));

            mockMvc.perform(get("/api/v1/podcasts/search/itunes").param("q", "Yolk").param("region", "fr").cookie(cSess))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].alreadyInLibrary").value(false));

            // 2. Subscribe with autoDownload=true & rolling retention maxEpisodesToKeep=1
            String subJson = mockMvc.perform(post("/api/v1/podcasts")
                            .cookie(cSess, cCsrf)
                            .header("X-CSRF-Token", sess.csrfTokenValue())
                            .header("X-Requested-With", "yolk-ui")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "feedUrl": "%s/feed.xml",
                                      "itunesId": "998877",
                                      "autoDownload": true,
                                      "autoDownloadCron": "0 * * * *",
                                      "maxEpisodesToKeep": 1,
                                      "maxNewEpisodes": 2,
                                      "downloadLatestNow": false
                                    }
                                    """.formatted(baseUrl)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.podcast.title").value("Yolk Science Cast"))
                    .andReturn().getResponse().getContentAsString();
            String podcastId = objectMapper.readTree(subJson).path("podcast").path("id").asText();

            // iTunes search now marks alreadyInLibrary=true!
            mockMvc.perform(get("/api/v1/podcasts/search/itunes").param("q", "Yolk").param("region", "fr").cookie(cSess))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].alreadyInLibrary").value(true));

            // Cover endpoint serves locally cached JPEG
            mockMvc.perform(get("/api/v1/podcasts/" + podcastId + "/cover").cookie(cSess))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Type", "image/jpeg"));

            // 3. Auto-download sweep downloads 2 episodes & rolling retention immediately purges older ep-001!
            mockMvc.perform(post("/api/v1/podcasts/sweep").param("force", "true")
                            .cookie(cSess, cCsrf)
                            .header("X-CSRF-Token", sess.csrfTokenValue())
                            .header("X-Requested-With", "yolk-ui"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.podcastsChecked").value(1))
                    .andExpect(jsonPath("$.episodesDownloaded").value(2))
                    .andExpect(jsonPath("$.episodesPurged").value(1));

            var remainingEps = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                    .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId)).fetch();
            assertThat(remainingEps).hasSize(1);
            var keptEp = remainingEps.getFirst();
            assertThat(keptEp.getGuid()).isEqualTo("ep-002");
            assertThat(keptEp.getChaptersJson()).contains("Reactor Core");

            // Verify real FFmpeg tagging on the downloaded episode MP3 via ffprobe!
            String probeJson = runCmd("ffprobe", "-v", "quiet", "-print_format", "json",
                    "-show_format", "-show_streams", keptEp.getFilePath());
            JsonNode probe = objectMapper.readTree(probeJson);
            assertThat(probe.path("format").path("tags").path("album").asText()).isEqualTo("Yolk Science Cast");
            assertThat(probe.path("format").path("tags").path("title").asText()).isEqualTo("Episode 2: Fusion");

            // Stream downloaded episode with Byte-Range 206 + playback session
            mockMvc.perform(get("/api/v1/audio/episodes/" + keptEp.getId() + "/stream")
                            .header("Range", "bytes=0-511").cookie(cSess))
                    .andExpect(status().isPartialContent())
                    .andExpect(header().string("Content-Length", "512"));

            // 4. OPML Export + Preview
            String opml = mockMvc.perform(get("/api/v1/podcasts/opml/export").cookie(cSess))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(opml).contains("<opml version=\"1.0\"").contains("Yolk Science Cast");

            mockMvc.perform(post("/api/v1/podcasts/opml/preview")
                            .cookie(cSess, cCsrf)
                            .header("X-CSRF-Token", sess.csrfTokenValue())
                            .header("X-Requested-With", "yolk-ui")
                            .contentType(MediaType.APPLICATION_XML)
                            .content(opml))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].alreadySubscribed").value(true));

            // 5. Dead-feed circuit-breaker trips after 3 consecutive failures -> disables autoDownload & queues Outbox!
            notificationOutbox.createChannel(new NotificationOutboxService.UpsertChannelInput(
                    "Ops Hook", "WEBHOOK", baseUrl + "/hook", null, Map.of(), Map.of(),
                    List.of("RSS_FEED_DISABLED", "RSS_FEED_FAILED"), true
            ));
            settingsRegistry.updateBatch(Map.of("podcasts.circuit_breaker_threshold", "3"), admin.id());
            feedBroken.set(true);

            mockMvc.perform(post("/api/v1/podcasts/sweep").param("force", "true")
                            .cookie(cSess, cCsrf).header("X-CSRF-Token", sess.csrfTokenValue()).header("X-Requested-With", "yolk-ui"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.feedsDisabledByCircuitBreaker").value(0));

            mockMvc.perform(post("/api/v1/podcasts/sweep").param("force", "true")
                            .cookie(cSess, cCsrf).header("X-CSRF-Token", sess.csrfTokenValue()).header("X-Requested-With", "yolk-ui"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.feedsDisabledByCircuitBreaker").value(0));

            mockMvc.perform(post("/api/v1/podcasts/sweep").param("force", "true")
                            .cookie(cSess, cCsrf).header("X-CSRF-Token", sess.csrfTokenValue()).header("X-Requested-With", "yolk-ui"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.feedsDisabledByCircuitBreaker").value(1));

            var podAfter = readDsl.selectFrom(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(podcastId)).fetchOne();
            assertThat(podAfter.getAutoDownload()).isEqualTo(0);
            assertThat(podAfter.getFailedCheckCount()).isEqualTo(3);

            int disabledNotifs = readDsl.selectCount().from(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                    .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.EVENT_TYPE.eq("RSS_FEED_DISABLED"))
                    .fetchOneInto(Integer.class);
            assertThat(disabledNotifs).isGreaterThanOrEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    private static String runCmd(String... args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) throw new IllegalStateException("Command failed (" + code + "): " + out);
        return out;
    }
}
