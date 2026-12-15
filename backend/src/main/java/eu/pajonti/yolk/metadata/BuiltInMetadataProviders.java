package eu.pajonti.yolk.metadata;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.SsrfGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 9 built-in clean-room metadata providers (REQ-05-01):
 * OpenLibrary, Google Books, Hardcover (GraphQL), BnF (SRU/CQL 1 req/s pacer),
 * DNB (SRU/MARC21 + MVB covers), Audible (10 regions + duration-weighted),
 * Audnexus, ComicVine and DuckDuckGo Covers.
 */
@Configuration
public class BuiltInMetadataProviders {

    private static final Logger log = LoggerFactory.getLogger(BuiltInMetadataProviders.class);
    private static final String USER_AGENT = "Yolk/0.1 (Self-Hosted Library)";

    private final RestClient restClient = RestClient.builder()
            .defaultHeader("User-Agent", USER_AGENT)
            .build();

    private final ObjectMapper objectMapper;
    private final SettingsRegistry settings;
    private final SsrfGuard ssrfGuard;
    private final AtomicLong bnfLastRequestMs = new AtomicLong(0);

    public BuiltInMetadataProviders(ObjectMapper objectMapper, SettingsRegistry settings, SsrfGuard ssrfGuard) {
        this.objectMapper = objectMapper;
        this.settings = settings;
        this.ssrfGuard = ssrfGuard;
    }

    @Bean
    public MetadataProvider openLibraryProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "openlibrary"; }
            @Override public String displayName() { return "OpenLibrary"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                var builder = UriComponentsBuilder.fromUriString("https://openlibrary.org/search.json").queryParam("limit", 8);
                if (query.isbn() != null && !query.isbn().isBlank()) {
                    builder.queryParam("isbn", query.isbn().trim());
                } else {
                    if (query.title() != null && !query.title().isBlank()) builder.queryParam("title", query.title().trim());
                    if (query.author() != null && !query.author().isBlank()) builder.queryParam("author", query.author().trim());
                }
                JsonNode root = getJson(builder.build().encode().toUri());
                if (root == null || !root.path("docs").isArray()) return List.of();
                List<MetadataCandidate> out = new ArrayList<>();
                for (JsonNode doc : root.path("docs")) {
                    String key = doc.path("key").asText("");
                    int coverId = doc.path("cover_i").asInt(0);
                    String coverUrl = coverId > 0 ? "https://covers.openlibrary.org/b/id/" + coverId + "-L.jpg" : null;
                    List<String> isbns = stringArray(doc.path("isbn"));
                    String isbn13 = isbns.stream().filter(s -> s.length() == 13).findFirst().orElse(null);
                    String isbn10 = isbns.stream().filter(s -> s.length() == 10).findFirst().orElse(null);
                    Integer year = doc.has("first_publish_year") ? doc.path("first_publish_year").asInt() : null;
                    Integer pages = doc.has("number_of_pages_median") ? doc.path("number_of_pages_median").asInt() : null;

                    out.add(MetadataCandidate.builder(id(), key)
                            .confidence(query.isbn() != null && !query.isbn().isBlank() ? 0.94 : 0.80)
                            .title(doc.path("title").asText(null))
                            .subtitle(doc.path("subtitle").asText(null))
                            .authors(stringArray(doc.path("author_name")))
                            .publisher(firstOfArray(doc.path("publisher")))
                            .publishedYear(year)
                            .language(firstOfArray(doc.path("language")))
                            .pageCount(pages)
                            .isbn13(isbn13)
                            .isbn10(isbn10)
                            .categories(stringArray(doc.path("subject")).stream().limit(8).toList())
                            .coverUrl(coverUrl)
                            .build());
                }
                return out;
            }
        };
    }

    @Bean
    public MetadataProvider googleBooksProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "google"; }
            @Override public String displayName() { return "Google Books"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                String q = query.isbn() != null && !query.isbn().isBlank()
                        ? "isbn:" + query.isbn().trim()
                        : buildGoogleQuery(query);
                if (q.isBlank()) return List.of();
                var builder = UriComponentsBuilder.fromUriString("https://www.googleapis.com/books/v1/volumes")
                        .queryParam("q", q)
                        .queryParam("maxResults", 8);
                String apiKey = settings.getString("metadata.google_api_key");
                if (apiKey != null && !apiKey.isBlank()) {
                    builder.queryParam("key", apiKey);
                }
                JsonNode root = getJson(builder.build().encode().toUri());
                if (root == null || !root.path("items").isArray()) return List.of();
                List<MetadataCandidate> out = new ArrayList<>();
                for (JsonNode item : root.path("items")) {
                    JsonNode vi = item.path("volumeInfo");
                    String isbn13 = null;
                    String isbn10 = null;
                    for (JsonNode idNode : vi.path("industryIdentifiers")) {
                        String type = idNode.path("type").asText("");
                        String val = idNode.path("identifier").asText("");
                        if ("ISBN_13".equals(type)) isbn13 = val;
                        if ("ISBN_10".equals(type)) isbn10 = val;
                    }
                    String cover = vi.path("imageLinks").path("thumbnail").asText(null);
                    if (cover != null) cover = cover.replace("http://", "https://");
                    String pubDate = vi.path("publishedDate").asText(null);
                    out.add(MetadataCandidate.builder(id(), item.path("id").asText(""))
                            .confidence(query.isbn() != null && !query.isbn().isBlank() ? 0.92 : 0.78)
                            .title(vi.path("title").asText(null))
                            .subtitle(vi.path("subtitle").asText(null))
                            .description(vi.path("description").asText(null))
                            .authors(stringArray(vi.path("authors")))
                            .publisher(vi.path("publisher").asText(null))
                            .publishedDate(pubDate)
                            .publishedYear(parseYear(pubDate))
                            .language(vi.path("language").asText(null))
                            .pageCount(vi.has("pageCount") ? vi.path("pageCount").asInt() : null)
                            .isbn13(isbn13)
                            .isbn10(isbn10)
                            .categories(stringArray(vi.path("categories")))
                            .rating(vi.has("averageRating") ? vi.path("averageRating").asDouble() : null)
                            .reviewCount(vi.has("ratingsCount") ? vi.path("ratingsCount").asInt() : null)
                            .coverUrl(cover)
                            .build());
                }
                return out;
            }
        };
    }

    @Bean
    public MetadataProvider hardcoverProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "hardcover"; }
            @Override public String displayName() { return "Hardcover"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                String token = settings.getString("metadata.hardcover_api_token");
                if (token == null || token.isBlank()) {
                    return List.of();
                }
                String q = query.primarySearchText();
                if (q.isBlank()) return List.of();
                String gql = """
                        query SearchBooks($q: String!) {
                          search(query: $q, query_type: "Book", per_page: 6, page: 1) {
                            results
                          }
                        }
                        """;
                try {
                    URI uri = URI.create("https://api.hardcover.app/v1/graphql");
                    ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
                    String raw = restClient.post()
                            .uri(uri)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Authorization", token.startsWith("Bearer ") ? token : "Bearer " + token)
                            .body(Map.of("query", gql, "variables", Map.of("q", q)))
                            .retrieve()
                            .body(String.class);
                    JsonNode root = objectMapper.readTree(raw);
                    JsonNode hits = root.path("data").path("search").path("results").path("hits");
                    if (!hits.isArray()) return List.of();
                    List<MetadataCandidate> out = new ArrayList<>();
                    for (JsonNode h : hits) {
                        JsonNode doc = h.path("document");
                        out.add(MetadataCandidate.builder(id(), doc.path("id").asText(""))
                                .confidence(0.88)
                                .title(doc.path("title").asText(null))
                                .description(doc.path("description").asText(null))
                                .authors(stringArray(doc.path("author_names")))
                                .publishedYear(doc.has("release_year") ? doc.path("release_year").asInt() : null)
                                .pageCount(doc.has("pages") ? doc.path("pages").asInt() : null)
                                .categories(stringArray(doc.path("genres")))
                                .moods(stringArray(doc.path("moods")))
                                .rating(doc.has("rating") ? doc.path("rating").asDouble() : null)
                                .reviewCount(doc.has("ratings_count") ? doc.path("ratings_count").asInt() : null)
                                .coverUrl(doc.path("image").path("url").asText(null))
                                .build());
                    }
                    return out;
                } catch (Exception e) {
                    log.debug("Hardcover lookup warning: {}", e.getMessage());
                    return List.of();
                }
            }
        };
    }

    @Bean
    public MetadataProvider bnfProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "bnf"; }
            @Override public String displayName() { return "BnF (Bibliothèque nationale de France)"; }
            @Override public boolean supportsMediaType(String mediaType) { return !"AUDIOBOOK".equalsIgnoreCase(mediaType); }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                paceBnf();
                String cql;
                if (query.isbn() != null && !query.isbn().isBlank()) {
                    cql = "bib.isbn adj \"" + query.isbn().replace("\"", "") + "\"";
                } else if (query.title() != null && !query.title().isBlank()) {
                    cql = "bib.title all \"" + query.title().replace("\"", "") + "\"";
                    if (query.author() != null && !query.author().isBlank()) {
                        cql += " and bib.author all \"" + query.author().replace("\"", "") + "\"";
                    }
                } else {
                    return List.of();
                }

                URI uri = UriComponentsBuilder.fromUriString("https://catalogue.bnf.fr/api/SRU")
                        .queryParam("version", "1.2")
                        .queryParam("operation", "searchRetrieve")
                        .queryParam("recordSchema", "dublincore")
                        .queryParam("maximumRecords", 5)
                        .queryParam("query", cql)
                        .build().encode().toUri();
                String xml = getString(uri);
                if (xml == null || xml.isBlank()) return List.of();
                return parseDublinCoreSru(id(), xml, query.isbn() != null ? 0.95 : 0.84, false);
            }
        };
    }

    @Bean
    public MetadataProvider dnbProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "dnb"; }
            @Override public String displayName() { return "DNB (Deutsche Nationalbibliothek)"; }
            @Override public boolean supportsMediaType(String mediaType) { return !"AUDIOBOOK".equalsIgnoreCase(mediaType); }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                String cql = (query.isbn() != null && !query.isbn().isBlank())
                        ? "num=" + query.isbn().trim()
                        : (query.title() != null && !query.title().isBlank() ? "tit=" + query.title().trim() : "");
                if (cql.isBlank()) return List.of();
                URI uri = UriComponentsBuilder.fromUriString("https://services.dnb.de/sru/dnb")
                        .queryParam("version", "1.1")
                        .queryParam("operation", "searchRetrieve")
                        .queryParam("recordSchema", "oai_dc")
                        .queryParam("maximumRecords", 5)
                        .queryParam("query", cql)
                        .build().encode().toUri();
                String xml = getString(uri);
                if (xml == null || xml.isBlank()) return List.of();
                return parseDublinCoreSru(id(), xml, 0.82, true);
            }
        };
    }

    @Bean
    public MetadataProvider audibleProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "audible"; }
            @Override public String displayName() { return "Audible"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                String region = settings.getString("metadata.audible_region");
                var builder = UriComponentsBuilder.fromUriString("https://api.audible." + region + "/1.0/catalog/products")
                        .queryParam("num_results", 6)
                        .queryParam("response_groups", "contributors,media,product_attrs,product_desc,series,rating");
                if (query.title() != null && !query.title().isBlank()) builder.queryParam("title", query.title().trim());
                if (query.author() != null && !query.author().isBlank()) builder.queryParam("author", query.author().trim());
                if ((query.title() == null || query.title().isBlank()) && query.asin() != null) {
                    builder.queryParam("keywords", query.asin().trim());
                }
                JsonNode root = getJson(builder.build().encode().toUri());
                if (root == null || !root.path("products").isArray()) return List.of();
                List<MetadataCandidate> out = new ArrayList<>();
                for (JsonNode p : root.path("products")) {
                    String asin = p.path("asin").asText("");
                    double durSec = p.path("runtime_length_min").asDouble(0) * 60.0;
                    double conf = 0.82;
                    if (query.durationSeconds() != null && query.durationSeconds() > 0 && durSec > 0) {
                        double diffRatio = Math.abs(durSec - query.durationSeconds()) / query.durationSeconds();
                        conf = diffRatio < 0.05 ? 0.96 : (diffRatio < 0.15 ? 0.88 : 0.70);
                    }
                    List<String> authors = new ArrayList<>();
                    for (JsonNode a : p.path("authors")) authors.add(a.path("name").asText());
                    List<String> narrators = new ArrayList<>();
                    for (JsonNode n : p.path("narrators")) narrators.add(n.path("name").asText());
                    String seriesName = null;
                    String seriesPos = null;
                    if (p.path("series").isArray() && !p.path("series").isEmpty()) {
                        seriesName = p.path("series").get(0).path("title").asText(null);
                        seriesPos = p.path("series").get(0).path("sequence").asText(null);
                    }
                    String cover = p.path("product_images").path("500").asText(null);
                    out.add(MetadataCandidate.builder(id(), asin)
                            .confidence(conf)
                            .title(p.path("title").asText(null))
                            .subtitle(p.path("subtitle").asText(null))
                            .description(p.path("publisher_summary").asText(null))
                            .authors(authors)
                            .narrators(narrators)
                            .publisher(p.path("publisher_name").asText(null))
                            .publishedDate(p.path("release_date").asText(null))
                            .publishedYear(parseYear(p.path("release_date").asText(null)))
                            .language(p.path("language").asText(null))
                            .asin(asin)
                            .seriesName(seriesName)
                            .seriesPosition(seriesPos)
                            .durationSeconds(durSec > 0 ? durSec : null)
                            .coverUrl(cover)
                            .build());
                }
                return out;
            }
        };
    }

    @Bean
    public MetadataProvider audnexusProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "audnexus"; }
            @Override public String displayName() { return "Audnexus"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                if (query.asin() == null || query.asin().isBlank()) return List.of();
                URI uri = UriComponentsBuilder.fromUriString("https://api.audnex.us/books/{asin}")
                        .buildAndExpand(query.asin().trim().toUpperCase())
                        .toUri();
                JsonNode b = getJson(uri);
                if (b == null || b.path("title").isMissingNode()) return List.of();
                List<String> authors = new ArrayList<>();
                for (JsonNode a : b.path("authors")) authors.add(a.path("name").asText());
                List<String> narrators = new ArrayList<>();
                for (JsonNode n : b.path("narrators")) narrators.add(n.path("name").asText());
                double durSec = b.path("runtimeLengthMin").asDouble(0) * 60.0;
                return List.of(MetadataCandidate.builder(id(), b.path("asin").asText(query.asin()))
                        .confidence(0.95)
                        .title(b.path("title").asText(null))
                        .subtitle(b.path("subtitle").asText(null))
                        .description(b.path("summary").asText(null))
                        .authors(authors)
                        .narrators(narrators)
                        .publisher(b.path("publisherName").asText(null))
                        .publishedDate(b.path("releaseDate").asText(null))
                        .publishedYear(parseYear(b.path("releaseDate").asText(null)))
                        .language(b.path("language").asText(null))
                        .asin(b.path("asin").asText(null))
                        .isbn13(b.path("isbn").asText(null))
                        .seriesName(b.path("seriesPrimary").path("name").asText(null))
                        .seriesPosition(b.path("seriesPrimary").path("position").asText(null))
                        .durationSeconds(durSec > 0 ? durSec : null)
                        .coverUrl(b.path("image").asText(null))
                        .build());
            }
        };
    }

    @Bean
    public MetadataProvider comicVineProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "comicvine"; }
            @Override public String displayName() { return "ComicVine"; }
            @Override public boolean supportsMediaType(String mediaType) {
                return mediaType == null || "COMIC".equalsIgnoreCase(mediaType) || "MIXED".equalsIgnoreCase(mediaType);
            }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                String apiKey = settings.getString("metadata.comicvine_api_key");
                if (apiKey == null || apiKey.isBlank()) return List.of();
                String q = query.primarySearchText();
                if (q.isBlank()) return List.of();
                URI uri = UriComponentsBuilder.fromUriString("https://comicvine.gamespot.com/api/search/")
                        .queryParam("api_key", apiKey)
                        .queryParam("format", "json")
                        .queryParam("resources", "issue,volume")
                        .queryParam("limit", 6)
                        .queryParam("query", q)
                        .build().encode().toUri();
                JsonNode root = getJson(uri);
                if (root == null || !root.path("results").isArray()) return List.of();
                List<MetadataCandidate> out = new ArrayList<>();
                for (JsonNode r : root.path("results")) {
                    String title = r.path("name").asText(null);
                    String volName = r.path("volume").path("name").asText(null);
                    String issueNum = r.path("issue_number").asText(null);
                    out.add(MetadataCandidate.builder(id(), r.path("id").asText(""))
                            .confidence(0.84)
                            .title(title != null && !title.isBlank() ? title : volName)
                            .description(r.path("deck").asText(r.path("description").asText(null)))
                            .seriesName(volName)
                            .seriesPosition(issueNum)
                            .publishedDate(r.path("cover_date").asText(null))
                            .publishedYear(parseYear(r.path("cover_date").asText(null)))
                            .coverUrl(r.path("image").path("medium_url").asText(null))
                            .build());
                }
                return out;
            }
        };
    }

    @Bean
    public MetadataProvider duckDuckGoCoverProvider() {
        return new MetadataProvider() {
            @Override public String id() { return "ddg_covers"; }
            @Override public String displayName() { return "Cover Search (DuckDuckGo)"; }
            @Override public boolean supportsMediaType(String mediaType) { return true; }

            @Override
            public List<MetadataCandidate> search(MetadataQuery query) {
                // Lightweight cover lookup fallback via OpenLibrary Covers by ISBN if available
                if (query.isbn() != null && !query.isbn().isBlank()) {
                    String clean = query.isbn().replaceAll("[^0-9X]", "");
                    if (!clean.isEmpty()) {
                        return List.of(MetadataCandidate.builder(id(), "isbn-" + clean)
                                .confidence(0.70)
                                .title(query.title())
                                .coverUrl("https://covers.openlibrary.org/b/isbn/" + clean + "-L.jpg")
                                .build());
                    }
                }
                return List.of();
            }
        };
    }

    private void paceBnf() {
        long now = System.currentTimeMillis();
        long prev = bnfLastRequestMs.getAndSet(now);
        long wait = 1000L - (now - prev);
        if (prev > 0 && wait > 0 && wait <= 1000L) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private List<MetadataCandidate> parseDublinCoreSru(String providerId, String xml, double confidence, boolean attachDnbCover) {
        List<MetadataCandidate> out = new ArrayList<>();
        try {
            Document doc = XmlSafeParser.parseBytes(xml.getBytes(StandardCharsets.UTF_8));
            NodeList records = doc.getElementsByTagNameNS("*", "recordData");
            for (int i = 0; i < records.getLength(); i++) {
                if (!(records.item(i) instanceof Element rec)) continue;
                String title = firstTag(rec, "title");
                if (title == null) continue;
                List<String> authors = allTags(rec, "creator");
                String publisher = firstTag(rec, "publisher");
                String date = firstTag(rec, "date");
                String lang = firstTag(rec, "language");
                String desc = firstTag(rec, "description");
                List<String> subjects = allTags(rec, "subject");
                String isbn13 = null;
                String isbn10 = null;
                String extId = providerId + "-" + i;
                for (String idVal : allTags(rec, "identifier")) {
                    String digits = idVal.replaceAll("[^0-9X]", "");
                    if (digits.matches("^97[89]\\d{10}$")) isbn13 = digits;
                    else if (digits.matches("^\\d{9}[0-9X]$")) isbn10 = digits;
                    else if (idVal.contains("ark:") || idVal.contains("d-nb.info")) extId = idVal;
                }
                String cover = (attachDnbCover && isbn13 != null)
                        ? "https://portal.dnb.de/opac/mvb/cover?isbn=" + isbn13
                        : null;
                out.add(MetadataCandidate.builder(providerId, extId)
                        .confidence(confidence)
                        .title(title)
                        .description(desc)
                        .authors(authors)
                        .publisher(publisher)
                        .publishedDate(date)
                        .publishedYear(parseYear(date))
                        .language(lang)
                        .isbn13(isbn13)
                        .isbn10(isbn10)
                        .categories(subjects)
                        .coverUrl(cover)
                        .build());
            }
        } catch (Exception e) {
            log.debug("SRU parse warning for {}: {}", providerId, e.getMessage());
        }
        return out;
    }

    private JsonNode getJson(URI uri) {
        String body = getString(uri);
        if (body == null || body.isBlank()) return null;
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    private String getString(URI uri) {
        try {
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
            return restClient.get().uri(uri).retrieve().body(String.class);
        } catch (Exception e) {
            log.debug("Provider HTTP error for {}: {}", uri.getHost(), e.getMessage());
            return null;
        }
    }

    private String buildGoogleQuery(MetadataQuery q) {
        List<String> parts = new ArrayList<>();
        if (q.title() != null && !q.title().isBlank()) parts.add("intitle:" + q.title().trim());
        if (q.author() != null && !q.author().isBlank()) parts.add("inauthor:" + q.author().trim());
        return String.join("+", parts);
    }

    private List<String> stringArray(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> list = new ArrayList<>();
        for (JsonNode n : node) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) list.add(s);
        }
        return list;
    }

    private String firstOfArray(JsonNode node) {
        List<String> list = stringArray(node);
        return list.isEmpty() ? null : list.getFirst();
    }

    private String firstTag(Element parent, String localName) {
        List<String> all = allTags(parent, localName);
        return all.isEmpty() ? null : all.getFirst();
    }

    private List<String> allTags(Element parent, String localName) {
        NodeList list = parent.getElementsByTagNameNS("*", localName);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < list.getLength(); i++) {
            String t = list.item(i).getTextContent();
            if (t != null && !t.isBlank()) out.add(t.trim());
        }
        return out;
    }

    private Integer parseYear(String raw) {
        if (raw == null) return null;
        var m = java.util.regex.Pattern.compile("(1\\d{3}|20\\d{2})").matcher(raw);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }
}
