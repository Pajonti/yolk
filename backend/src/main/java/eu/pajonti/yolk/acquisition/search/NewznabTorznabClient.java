package eu.pajonti.yolk.acquisition.search;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.jooq.tables.records.IndexersRecord;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardened Newznab/Torznab XML search client with canned-feed detection and release metadata parsing.
 */
@Component
public class NewznabTorznabClient {

    private static final Logger log = LoggerFactory.getLogger(NewznabTorznabClient.class);

    private static final Pattern FORMAT_PATTERN = Pattern.compile("(?i)\\b(KEPUB|EPUB|AZW3|MOBI|PDF|CBZ|CBR|M4B|M4A|MP3|FLAC|OPUS|OGG|AAC|FB2|DJVU)\\b");
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(19[5-9]\\d|20[0-3]\\d)\\b");
    private static final Pattern NARRATOR_PATTERN = Pattern.compile("(?i)(?:read by|narrated by|lu par|narrator[:\\s]+)\\s*([\\p{L} .'-]{3,40})");
    private static final Pattern LANG_FR = Pattern.compile("(?i)(?:\\bFRENCH\\b|\\bVFF\\b|\\bFR\\b|\\[FR\\]|\\(FR\\)|FRAN[CÇ]AIS)");
    private static final Pattern LANG_EN = Pattern.compile("(?i)(?:\\bENGLISH\\b|\\bENG\\b|\\[EN\\]|\\(EN\\))");
    private static final Pattern LANG_DE = Pattern.compile("(?i)(?:\\bGERMAN\\b|\\bDEUTSCH\\b|\\[DE\\]|\\(DE\\))");
    private static final Pattern LANG_ES = Pattern.compile("(?i)(?:\\bSPANISH\\b|\\bESPA[NÑ]OL\\b|\\[ES\\]|\\(ES\\))");
    private static final Pattern LANG_IT = Pattern.compile("(?i)(?:\\bITALIAN\\b|\\bITALIANO\\b|\\[IT\\]|\\(IT\\))");

    private final IndexerService indexerService;
    private final SsrfGuard ssrfGuard;
    private final HttpClient httpClient;

    public NewznabTorznabClient(IndexerService indexerService, SsrfGuard ssrfGuard) {
        this.indexerService = indexerService;
        this.ssrfGuard = ssrfGuard;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public record IndexerSearchOutcome(
            List<ReleaseCandidate.RawRelease> releases,
            ReleaseCandidate.IndexerTrace trace
    ) {}

    public IndexerSearchOutcome searchIndexer(
            IndexersRecord indexer,
            List<QueryCascadeBuilder.SearchQueryVariant> cascade,
            String mediaSlot,
            Set<String> expectedTitleTokens
    ) {
        long start = System.currentTimeMillis();
        String apiKey = indexerService.decryptApiKey(indexer);
        List<Integer> cats = indexerService.resolveEffectiveCategories(indexer, mediaSlot);
        String catParam = cats.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("");

        List<ReleaseCandidate.RawRelease> collected = new ArrayList<>();
        Set<String> seenGuids = new HashSet<>();
        boolean cannedDetected = false;

        for (QueryCascadeBuilder.SearchQueryVariant variant : cascade) {
            if (!indexerService.tryConsumeQuota(indexer.getId(), "SEARCH")) {
                long elapsed = System.currentTimeMillis() - start;
                return new IndexerSearchOutcome(collected, new ReleaseCandidate.IndexerTrace(
                        indexer.getId(), indexer.getName(), "QUOTA_OR_COOLDOWN", collected.size(), false, elapsed, "24h quota or cooldown active"));
            }

            try {
                String url = buildSearchUrl(indexer.getBaseUrl(), apiKey, catParam, variant);
                URI uri = URI.create(url);
                ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);

                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", "Yolk/1.0")
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                int status = resp.statusCode();
                if (status == 429 || status >= 500) {
                    indexerService.recordFailureWithCooldown(indexer.getId(), "HTTP " + status);
                    long elapsed = System.currentTimeMillis() - start;
                    return new IndexerSearchOutcome(collected, new ReleaseCandidate.IndexerTrace(
                            indexer.getId(), indexer.getName(), "COOLDOWN", collected.size(), false, elapsed, "HTTP " + status));
                }
                if (status < 200 || status >= 300) {
                    long elapsed = System.currentTimeMillis() - start;
                    return new IndexerSearchOutcome(collected, new ReleaseCandidate.IndexerTrace(
                            indexer.getId(), indexer.getName(), "ERROR", collected.size(), false, elapsed, "HTTP " + status));
                }

                List<ReleaseCandidate.RawRelease> parsed = parseRssFeed(resp.body(), indexer);
                indexerService.recordSuccess(indexer.getId());

                if (!parsed.isEmpty()) {
                    if (isCannedIrrelevantFeed(parsed, expectedTitleTokens)) {
                        cannedDetected = true;
                        log.info("Filtered canned/unrelated feed from indexer '{}' ({} items)", indexer.getName(), parsed.size());
                        continue;
                    }
                    for (ReleaseCandidate.RawRelease r : parsed) {
                        if (indexer.getFreeleechOnly() == 1 && !r.freeleech()) {
                            continue;
                        }
                        String key = r.infoHash() != null && !r.infoHash().isBlank() ? r.infoHash().toLowerCase(Locale.ROOT) : r.guid();
                        if (seenGuids.add(key)) {
                            collected.add(r);
                        }
                    }
                    // Stop cascading on this indexer once a higher-priority query yields relevant hits
                    if (!collected.isEmpty()) {
                        break;
                    }
                }
            } catch (Exception e) {
                if (isTransientFailure(e)) {
                    indexerService.recordFailureWithCooldown(indexer.getId(), e.getMessage());
                }
                long elapsed = System.currentTimeMillis() - start;
                return new IndexerSearchOutcome(collected, new ReleaseCandidate.IndexerTrace(
                        indexer.getId(), indexer.getName(), "ERROR", collected.size(), cannedDetected, elapsed, e.getMessage()));
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        String status = cannedDetected && collected.isEmpty() ? "CANNED_FILTERED" : "OK";
        return new IndexerSearchOutcome(collected, new ReleaseCandidate.IndexerTrace(
                indexer.getId(), indexer.getName(), status, collected.size(), cannedDetected, elapsed, null));
    }

    /**
     * Detects broken indexers that ignore query parameters and return their generic frontpage/latest feed:
     * if >= 4 items are returned and ZERO items share even a single significant token with the searched book,
     * treat the response as a canned feed and discard it.
     */
    public static boolean isCannedIrrelevantFeed(List<ReleaseCandidate.RawRelease> items, Set<String> expectedTokens) {
        if (items == null || items.size() < 4 || expectedTokens == null || expectedTokens.isEmpty()) {
            return false;
        }
        int matchedItems = 0;
        for (ReleaseCandidate.RawRelease item : items) {
            String folded = TextNormalizer.foldForSearch(item.title());
            for (String tok : expectedTokens) {
                if (tok.length() >= 3 && folded.contains(tok)) {
                    matchedItems++;
                    break;
                }
            }
        }
        return matchedItems == 0;
    }

    public List<ReleaseCandidate.RawRelease> parseRssFeed(byte[] xmlBytes, IndexersRecord indexer) throws Exception {
        Document doc = XmlSafeParser.parseBytes(xmlBytes);
        NodeList items = doc.getElementsByTagName("item");
        List<ReleaseCandidate.RawRelease> out = new ArrayList<>(items.getLength());
        String protocol = "NEWZNAB".equalsIgnoreCase(indexer.getProtocol()) ? "USENET" : "TORRENT";

        for (int i = 0; i < items.getLength(); i++) {
            if (!(items.item(i) instanceof Element item)) continue;
            String title = childText(item, "title");
            if (title == null || title.isBlank()) continue;
            String guid = childText(item, "guid");
            String link = childText(item, "link");
            String comments = childText(item, "comments");
            String pubDate = childText(item, "pubDate");

            String enclosureUrl = null;
            long sizeBytes = parseLongSafe(childText(item, "size"));
            NodeList enclosures = item.getElementsByTagName("enclosure");
            if (enclosures.getLength() > 0 && enclosures.item(0) instanceof Element enc) {
                enclosureUrl = enc.getAttribute("url");
                if (sizeBytes <= 0) sizeBytes = parseLongSafe(enc.getAttribute("length"));
            }

            Map<String, String> attrs = new HashMap<>();
            List<Integer> categories = new ArrayList<>();
            NodeList children = item.getChildNodes();
            for (int c = 0; c < children.getLength(); c++) {
                Node n = children.item(c);
                if (!(n instanceof Element el)) continue;
                String local = el.getLocalName() != null ? el.getLocalName() : el.getTagName();
                if ("attr".equalsIgnoreCase(local) || local.endsWith(":attr")) {
                    String name = el.getAttribute("name");
                    String value = el.getAttribute("value");
                    if (!name.isBlank() && !value.isBlank()) {
                        String key = name.toLowerCase(Locale.ROOT);
                        if ("category".equals(key)) {
                            parseIntOpt(value).ifPresent(categories::add);
                        } else {
                            attrs.put(key, value);
                        }
                    }
                }
            }

            if (sizeBytes <= 0 && attrs.containsKey("size")) {
                sizeBytes = parseLongSafe(attrs.get("size"));
            }
            int seeders = parseIntOpt(attrs.get("seeders")).orElse("USENET".equals(protocol) ? 100 : 0);
            int peers = parseIntOpt(attrs.get("peers")).orElse(seeders);
            String infoHash = attrs.getOrDefault("infohash", "");
            double dlFactor = parseDoubleSafe(attrs.get("downloadvolumefactor"), 1.0);
            boolean freeleech = dlFactor == 0.0 || "true".equalsIgnoreCase(attrs.get("freeleech"))
                    || title.toLowerCase(Locale.ROOT).contains("freeleech");

            String downloadUrl = (enclosureUrl != null && !enclosureUrl.isBlank()) ? enclosureUrl : link;
            String finalGuid = (guid != null && !guid.isBlank()) ? guid : (downloadUrl != null ? downloadUrl : title);

            out.add(parseTitleEnriched(
                    indexer.getId(), indexer.getName(), indexer.getPriority(), protocol,
                    finalGuid, title.trim(), downloadUrl, comments != null ? comments : link,
                    infoHash.isBlank() ? null : infoHash.toLowerCase(Locale.ROOT),
                    sizeBytes, seeders, peers, freeleech, pubDate, categories
            ));
        }
        return out;
    }

    public static ReleaseCandidate.RawRelease parseTitleEnriched(
            String indexerId, String indexerName, int indexerPriority, String protocol,
            String guid, String title, String downloadUrl, String infoUrl, String infoHash,
            long sizeBytes, int seeders, int peers, boolean freeleech, String pubDate, List<Integer> categories
    ) {
        String detectedFormat = detectFormat(title);
        String detectedLanguage = detectLanguage(title);
        String lower = title.toLowerCase(Locale.ROOT);
        boolean retail = lower.contains("retail");
        boolean unabridged = lower.contains("unabridged") || lower.contains("integrale") || lower.contains("intégrale");
        boolean abridged = !unabridged && (lower.contains("abridged") || lower.contains("abrégé") || lower.contains("abrege"));

        String narrator = null;
        Matcher nm = NARRATOR_PATTERN.matcher(title);
        if (nm.find()) {
            narrator = nm.group(1).trim();
        }
        Integer year = null;
        Matcher ym = YEAR_PATTERN.matcher(title);
        while (ym.find()) {
            year = Integer.parseInt(ym.group(1));
        }

        return new ReleaseCandidate.RawRelease(
                indexerId, indexerName, indexerPriority, protocol, guid, title, downloadUrl, infoUrl, infoHash,
                sizeBytes, seeders, peers, freeleech, pubDate, categories, detectedFormat, detectedLanguage,
                retail, unabridged, abridged, narrator, year, false, null, null
        );
    }

    public static String detectFormat(String title) {
        if (title == null) return "UNKNOWN";
        Matcher m = FORMAT_PATTERN.matcher(title);
        if (m.find()) {
            return m.group(1).toUpperCase(Locale.ROOT);
        }
        return "UNKNOWN";
    }

    public static String detectLanguage(String title) {
        if (title == null) return null;
        if (LANG_FR.matcher(title).find()) return "fr";
        if (LANG_EN.matcher(title).find()) return "en";
        if (LANG_DE.matcher(title).find()) return "de";
        if (LANG_ES.matcher(title).find()) return "es";
        if (LANG_IT.matcher(title).find()) return "it";
        return null;
    }

    private String buildSearchUrl(String baseUrl, String apiKey, String catParam, QueryCascadeBuilder.SearchQueryVariant variant) {
        StringBuilder sb = new StringBuilder(baseUrl);
        sb.append(baseUrl.contains("?") ? "&" : "?");
        sb.append("t=search");
        sb.append("&q=").append(URLEncoder.encode(variant.query(), StandardCharsets.UTF_8));
        if (!catParam.isBlank()) {
            sb.append("&cat=").append(URLEncoder.encode(catParam, StandardCharsets.UTF_8));
        }
        if (apiKey != null && !apiKey.isBlank()) {
            sb.append("&apikey=").append(URLEncoder.encode(apiKey, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String childText(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        if (nodes.getLength() == 0) return null;
        String text = nodes.item(0).getTextContent();
        return text == null ? null : text.trim();
    }

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        try { return Long.parseLong(raw.trim()); } catch (NumberFormatException e) { return 0L; }
    }

    private static Optional<Integer> parseIntOpt(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        try { return Optional.of(Integer.parseInt(raw.trim())); } catch (NumberFormatException e) { return Optional.empty(); }
    }

    private static double parseDoubleSafe(String raw, double fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try { return Double.parseDouble(raw.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static boolean isTransientFailure(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("timeout") || msg.contains("timed out") || msg.contains("connection");
    }
}
