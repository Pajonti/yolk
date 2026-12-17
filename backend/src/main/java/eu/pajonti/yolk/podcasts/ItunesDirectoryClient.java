package eu.pajonti.yolk.podcasts;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.Podcasts;
import eu.pajonti.yolk.security.SsrfGuard;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * iTunes / Apple Podcasts directory search across 31 regions (SsrfGuard.Policy.STRICT)
 * with automatic alreadyInLibrary marking.
 */
@Service
public class ItunesDirectoryClient {

    public static final List<String> REGIONS = List.of(
            "us", "fr", "gb", "de", "ca", "au", "es", "it", "nl", "be", "ch",
            "at", "se", "no", "dk", "fi", "ie", "pt", "pl", "cz", "jp", "kr",
            "br", "mx", "ar", "in", "sg", "nz", "za", "tw", "hk"
    );

    public record ItunesPodcastResult(
            String itunesId,
            String title,
            String author,
            String feedUrl,
            String imageUrl,
            String itunesPageUrl,
            String primaryGenre,
            List<String> genres,
            int trackCount,
            boolean explicit,
            boolean alreadyInLibrary
    ) {}

    private final DSLContext readDsl;
    private final YolkProperties properties;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private volatile String baseUrl = "https://itunes.apple.com";

    public ItunesDirectoryClient(
            @Qualifier("readDsl") DSLContext readDsl,
            YolkProperties properties,
            SsrfGuard ssrfGuard,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.properties = properties;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    void setBaseUrlForTest(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public List<ItunesPodcastResult> search(String query, String region, int limit, String libraryId) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String country = (region == null || region.isBlank()) ? "us" : region.trim().toLowerCase(Locale.ROOT);
        if (!REGIONS.contains(country)) {
            country = "us";
        }
        int cappedLimit = Math.clamp(limit <= 0 ? 15 : limit, 1, 50);

        String url = baseUrl.replaceAll("/+$", "")
                + "/search?media=podcast&entity=podcast&country=" + country
                + "&limit=" + cappedLimit
                + "&term=" + URLEncoder.encode(query.trim(), StandardCharsets.UTF_8);

        URI uri = URI.create(url);
        if (baseUrl.startsWith("https://itunes.apple.com")) {
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
        }

        String raw;
        try {
            raw = restClient.get()
                    .uri(uri)
                    .header("User-Agent", "Yolk/" + properties.version())
                    .retrieve()
                    .body(String.class);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "iTunes directory search failed: " + e.getMessage());
        }

        Set<String> existingFeeds = new HashSet<>();
        Set<String> existingItunesIds = new HashSet<>();
        var existingRows = libraryId != null && !libraryId.isBlank()
                ? readDsl.select(Podcasts.PODCASTS.FEED_URL, Podcasts.PODCASTS.ITUNES_ID)
                        .from(Podcasts.PODCASTS)
                        .where(Podcasts.PODCASTS.LIBRARY_ID.eq(libraryId)).fetch()
                : readDsl.select(Podcasts.PODCASTS.FEED_URL, Podcasts.PODCASTS.ITUNES_ID)
                        .from(Podcasts.PODCASTS).fetch();
        for (var r : existingRows) {
            if (r.value1() != null) existingFeeds.add(PodcastRssParser.normalizeUrl(r.value1()));
            if (r.value2() != null) existingItunesIds.add(r.value2().trim());
        }

        List<ItunesPodcastResult> out = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode arr = root.path("results");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String feedUrl = n.path("feedUrl").asText("");
                    if (feedUrl.isBlank()) continue;
                    String itunesId = n.path("collectionId").asText("");
                    List<String> genres = new ArrayList<>();
                    if (n.path("genres").isArray()) {
                        for (JsonNode g : n.path("genres")) {
                            String gs = g.asText("").trim();
                            if (!gs.isBlank() && !"Podcasts".equalsIgnoreCase(gs)) genres.add(gs);
                        }
                    }
                    boolean already = existingFeeds.contains(PodcastRssParser.normalizeUrl(feedUrl))
                            || (!itunesId.isBlank() && existingItunesIds.contains(itunesId));
                    String image = n.path("artworkUrl600").asText("");
                    if (image.isBlank()) image = n.path("artworkUrl100").asText("");
                    out.add(new ItunesPodcastResult(
                            itunesId,
                            n.path("collectionName").asText(n.path("trackName").asText("Untitled")),
                            n.path("artistName").asText(""),
                            feedUrl,
                            image,
                            n.path("collectionViewUrl").asText(""),
                            n.path("primaryGenreName").asText(""),
                            genres,
                            n.path("trackCount").asInt(0),
                            "explicit".equalsIgnoreCase(n.path("collectionExplicitness").asText("")),
                            already
                    ));
                }
            }
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to parse iTunes response");
        }
        return out;
    }
}
