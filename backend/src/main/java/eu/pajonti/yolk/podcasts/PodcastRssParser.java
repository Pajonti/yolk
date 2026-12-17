package eu.pajonti.yolk.podcasts;

import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.audio.tools.FfmpegMetadataFormatter;
import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardened RSS / Atom podcast feed parser using XmlSafeParser (XXE disabled):
 * - Handles UTF-8 and ISO-8859-1 feeds cleanly
 * - Supports <enclosure> and <media:content> audio tags
 * - Extracts iTunes metadata (itunes:author, image, type, explicit, category, season, episode, duration)
 * - Parses Podlove Simple Chapters (<psc:chapters>) and Podcasting 2.0 (<podcast:chapters url="...">)
 */
@Component
public class PodcastRssParser {

    private static final Pattern XML_ENCODING_PATTERN = Pattern.compile(
            "encoding\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE
    );

    public record ParsedPodcastFeed(
            String title,
            String author,
            String description,
            String imageUrl,
            String language,
            String podcastType,
            boolean explicit,
            List<String> genres,
            List<ParsedEpisode> episodes
    ) {}

    public record ParsedEpisode(
            String guid,
            String title,
            String subtitle,
            String description,
            String season,
            String episodeNumber,
            String episodeType,
            String pubDate,
            String publishedAt,
            String enclosureUrl,
            long enclosureSizeBytes,
            String enclosureType,
            double durationSeconds,
            String chaptersJsonUrl,
            List<AudioPlaybackService.AudioChapterView> inlineChapters
    ) {}

    public ParsedPodcastFeed parse(byte[] rawBytes) throws Exception {
        byte[] normalized = normalizeToUtf8(rawBytes);
        Document doc = XmlSafeParser.parseBytes(normalized);
        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new IllegalArgumentException("Empty RSS document");
        }

        Element channel = firstDirectChildByLocalName(root, "channel");
        if (channel == null) {
            channel = root;
        }

        String title = textOfFirstChild(channel, "title", "Untitled Podcast");
        String author = firstNonBlank(
                textOfFirstChild(channel, "author", null),
                textOfFirstChild(channel, "managingEditor", null),
                textOfFirstChild(channel, "creator", null)
        );
        String description = firstNonBlank(
                textOfFirstChild(channel, "summary", null),
                textOfFirstChild(channel, "description", null)
        );
        String imageUrl = extractChannelImage(channel);
        String language = textOfFirstChild(channel, "language", null);
        String rawType = textOfFirstChild(channel, "type", "episodic");
        String podcastType = "serial".equalsIgnoreCase(rawType) ? "serial" : "episodic";
        String explicitStr = textOfFirstChild(channel, "explicit", "false");
        boolean explicit = "true".equalsIgnoreCase(explicitStr) || "yes".equalsIgnoreCase(explicitStr) || "explicit".equalsIgnoreCase(explicitStr);

        Set<String> genres = new LinkedHashSet<>();
        NodeList children = channel.getChildNodes();
        List<ParsedEpisode> episodes = new ArrayList<>();

        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (!(n instanceof Element el)) continue;
            String local = localName(el);
            if ("category".equals(local)) {
                String cat = el.getAttribute("text");
                if (cat == null || cat.isBlank()) cat = el.getTextContent();
                if (cat != null && !cat.isBlank()) genres.add(cat.trim());
            } else if ("item".equals(local) || "entry".equals(local)) {
                ParsedEpisode ep = parseItem(el);
                if (ep != null) episodes.add(ep);
            }
        }

        return new ParsedPodcastFeed(
                title.trim(),
                author != null ? author.trim() : null,
                description != null ? description.trim() : null,
                imageUrl,
                language != null ? language.trim() : null,
                podcastType,
                explicit,
                new ArrayList<>(genres),
                episodes
        );
    }

    private ParsedEpisode parseItem(Element item) {
        String title = textOfFirstChild(item, "title", "Untitled Episode").trim();
        String subtitle = textOfFirstChild(item, "subtitle", null);
        String description = firstNonBlank(
                textOfFirstChild(item, "encoded", null),
                textOfFirstChild(item, "summary", null),
                textOfFirstChild(item, "description", null)
        );
        String pubDate = firstNonBlank(
                textOfFirstChild(item, "pubDate", null),
                textOfFirstChild(item, "published", null)
        );
        String publishedAt = parsePublishedIso(pubDate);
        String season = textOfFirstChild(item, "season", null);
        String episodeNumber = textOfFirstChild(item, "episode", null);
        String episodeType = normalizeEpisodeType(textOfFirstChild(item, "episodeType", "full"));
        double durationSeconds = parseDurationSeconds(textOfFirstChild(item, "duration", null));

        // Extract audio URL from <enclosure> or <media:content>
        String enclosureUrl = null;
        long enclosureSize = 0L;
        String enclosureType = "audio/mpeg";

        Element enc = firstDirectChildByLocalName(item, "enclosure");
        if (enc != null && hasText(enc.getAttribute("url"))) {
            enclosureUrl = enc.getAttribute("url").trim();
            enclosureSize = parseLongSafe(enc.getAttribute("length"));
            if (hasText(enc.getAttribute("type"))) {
                enclosureType = enc.getAttribute("type").trim();
            }
        }
        if (enclosureUrl == null) {
            for (Element mc : directChildrenByLocalName(item, "content")) {
                String url = mc.getAttribute("url");
                String type = mc.getAttribute("type");
                String medium = mc.getAttribute("medium");
                if (hasText(url) && (type == null || type.isBlank() || type.startsWith("audio/") || "audio".equalsIgnoreCase(medium))) {
                    enclosureUrl = url.trim();
                    enclosureSize = parseLongSafe(mc.getAttribute("fileSize"));
                    if (hasText(type)) enclosureType = type.trim();
                    break;
                }
            }
        }

        String rawGuid = textOfFirstChild(item, "guid", null);
        String guid = hasText(rawGuid)
                ? rawGuid.trim()
                : (enclosureUrl != null ? normalizeUrl(enclosureUrl) : (title + "::" + (pubDate == null ? "" : pubDate)));

        // Podcasting 2.0 <podcast:chapters url="..." type="application/json+chapters" />
        String chaptersJsonUrl = null;
        // Podlove Simple Chapters <psc:chapters><psc:chapter start="..." title="..." /></psc:chapters>
        List<AudioPlaybackService.AudioChapterView> inlineChapters = new ArrayList<>();

        for (Element chEl : directChildrenByLocalName(item, "chapters")) {
            String url = chEl.getAttribute("url");
            if (hasText(url)) {
                chaptersJsonUrl = url.trim();
            }
            List<Element> pscChapters = directChildrenByLocalName(chEl, "chapter");
            if (!pscChapters.isEmpty()) {
                List<Double> starts = new ArrayList<>();
                List<String> titles = new ArrayList<>();
                for (Element c : pscChapters) {
                    String startStr = c.getAttribute("start");
                    String chTitle = c.getAttribute("title");
                    if (hasText(startStr)) {
                        try {
                            starts.add(FfmpegMetadataFormatter.parseTimestamp(startStr.trim()));
                            titles.add(hasText(chTitle) ? chTitle.trim() : "Chapter " + (starts.size()));
                        } catch (Exception ignored) {}
                    }
                }
                for (int i = 0; i < starts.size(); i++) {
                    double st = starts.get(i);
                    double en = (i + 1 < starts.size())
                            ? Math.max(st, starts.get(i + 1))
                            : (durationSeconds > st ? durationSeconds : st + 1.0);
                    inlineChapters.add(new AudioPlaybackService.AudioChapterView(i, st, en, titles.get(i), false));
                }
            }
        }

        return new ParsedEpisode(
                guid, title, subtitle, description, season, episodeNumber, episodeType,
                pubDate, publishedAt, enclosureUrl, enclosureSize, enclosureType,
                durationSeconds, chaptersJsonUrl, inlineChapters
        );
    }

    private String extractChannelImage(Element channel) {
        for (Element el : directChildrenByLocalName(channel, "image")) {
            String href = el.getAttribute("href");
            if (hasText(href)) return href.trim();
            String nestedUrl = textOfFirstChild(el, "url", null);
            if (hasText(nestedUrl)) return nestedUrl.trim();
        }
        return null;
    }

    private static byte[] normalizeToUtf8(byte[] raw) {
        if (raw == null || raw.length == 0) return new byte[0];
        String head = new String(raw, 0, Math.min(raw.length, 256), StandardCharsets.ISO_8859_1);
        Matcher m = XML_ENCODING_PATTERN.matcher(head);
        if (m.find()) {
            String enc = m.group(1).trim();
            if (!enc.equalsIgnoreCase("utf-8") && !enc.equalsIgnoreCase("utf8")) {
                try {
                    Charset cs = Charset.forName(enc);
                    String decoded = new String(raw, cs);
                    decoded = XML_ENCODING_PATTERN.matcher(decoded).replaceFirst("encoding=\"UTF-8\"");
                    return decoded.getBytes(StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
            }
        }
        // Validate UTF-8; fall back to ISO-8859-1 if invalid UTF-8 byte sequence detected
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw));
            return raw;
        } catch (CharacterCodingException e) {
            String decoded = new String(raw, StandardCharsets.ISO_8859_1);
            return decoded.getBytes(StandardCharsets.UTF_8);
        }
    }

    public static String normalizeUrl(String url) {
        if (url == null) return "";
        String trimmed = url.trim();
        int q = trimmed.indexOf('?');
        return (q > 0 ? trimmed.substring(0, q) : trimmed).toLowerCase(Locale.ROOT);
    }

    private static final DateTimeFormatter LENIENT_RSS_DATE = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss z", Locale.ENGLISH);
    private static final DateTimeFormatter LENIENT_RSS_OFFSET = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss Z", Locale.ENGLISH);

    private static String parsePublishedIso(String raw) {
        if (!hasText(raw)) return Instant.now().toString();
        String s = raw.trim();
        try {
            return ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toString();
        } catch (Exception ignored) {}
        String noDow = s.replaceFirst("^[A-Za-z]{3,9},\\s*", "");
        try {
            return ZonedDateTime.parse(noDow, LENIENT_RSS_DATE).toInstant().toString();
        } catch (Exception ignored) {}
        try {
            return OffsetDateTime.parse(noDow, LENIENT_RSS_OFFSET).toInstant().toString();
        } catch (Exception ignored) {}
        try {
            return OffsetDateTime.parse(s).toInstant().toString();
        } catch (Exception ignored) {}
        try {
            return Instant.parse(s).toString();
        } catch (Exception ignored) {}
        return Instant.now().toString();
    }

    private static double parseDurationSeconds(String raw) {
        if (!hasText(raw)) return 0.0;
        try {
            return Math.max(0.0, FfmpegMetadataFormatter.parseTimestamp(raw.trim()));
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static String normalizeEpisodeType(String raw) {
        if (!hasText(raw)) return "full";
        String low = raw.trim().toLowerCase(Locale.ROOT);
        return ("trailer".equals(low) || "bonus".equals(low)) ? low : "full";
    }

    private static Element firstDirectChildByLocalName(Element parent, String local) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && local.equalsIgnoreCase(localName(el))) {
                return el;
            }
        }
        return null;
    }

    private static List<Element> directChildrenByLocalName(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && local.equalsIgnoreCase(localName(el))) {
                out.add(el);
            }
        }
        return out;
    }

    private static String textOfFirstChild(Element parent, String local, String fallback) {
        Element el = firstDirectChildByLocalName(parent, local);
        if (el == null) return fallback;
        String text = el.getTextContent();
        return hasText(text) ? text.trim() : fallback;
    }

    private static String localName(Element el) {
        if (el.getLocalName() != null) return el.getLocalName();
        String tag = el.getTagName();
        int colon = tag.indexOf(':');
        return colon >= 0 ? tag.substring(colon + 1) : tag;
    }

    private static long parseLongSafe(String raw) {
        if (!hasText(raw)) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) {
            if (hasText(v)) return v;
        }
        return null;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
