package eu.pajonti.yolk.podcasts;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.jooq.tables.Podcasts;
import eu.pajonti.yolk.jooq.tables.records.PodcastsRecord;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * OPML 1.0 import preview & library export for Podcast subscriptions.
 */
@Service
public class OpmlService {

    public record OpmlFeedPreview(
            String title,
            String feedUrl,
            String htmlUrl,
            boolean alreadySubscribed
    ) {}

    private final DSLContext readDsl;

    public OpmlService(@Qualifier("readDsl") DSLContext readDsl) {
        this.readDsl = readDsl;
    }

    public List<OpmlFeedPreview> parseOpml(String opmlXml, String libraryId) throws Exception {
        if (opmlXml == null || opmlXml.isBlank()) {
            return List.of();
        }
        Document doc = XmlSafeParser.parseBytes(opmlXml.getBytes(StandardCharsets.UTF_8));
        NodeList outlines = doc.getElementsByTagName("outline");

        Set<String> existing = new HashSet<>();
        var q = libraryId != null && !libraryId.isBlank()
                ? readDsl.select(Podcasts.PODCASTS.FEED_URL).from(Podcasts.PODCASTS).where(Podcasts.PODCASTS.LIBRARY_ID.eq(libraryId)).fetchInto(String.class)
                : readDsl.select(Podcasts.PODCASTS.FEED_URL).from(Podcasts.PODCASTS).fetchInto(String.class);
        for (String f : q) {
            existing.add(PodcastRssParser.normalizeUrl(f));
        }

        List<OpmlFeedPreview> out = new ArrayList<>();
        Set<String> seenInFile = new HashSet<>();
        for (int i = 0; i < outlines.getLength(); i++) {
            if (!(outlines.item(i) instanceof Element el)) continue;
            String xmlUrl = el.getAttribute("xmlUrl");
            if (xmlUrl == null || xmlUrl.isBlank()) continue;
            String norm = PodcastRssParser.normalizeUrl(xmlUrl);
            if (!seenInFile.add(norm)) continue;
            String title = el.getAttribute("title");
            if (title == null || title.isBlank()) title = el.getAttribute("text");
            if (title == null || title.isBlank()) title = xmlUrl;
            String htmlUrl = el.getAttribute("htmlUrl");
            out.add(new OpmlFeedPreview(title.trim(), xmlUrl.trim(), htmlUrl == null ? "" : htmlUrl.trim(), existing.contains(norm)));
        }
        return out;
    }

    public String exportOpml(String libraryId, String libraryName) {
        List<PodcastsRecord> rows = libraryId != null && !libraryId.isBlank()
                ? readDsl.selectFrom(Podcasts.PODCASTS)
                        .where(Podcasts.PODCASTS.LIBRARY_ID.eq(libraryId))
                        .orderBy(Podcasts.PODCASTS.SORT_TITLE.asc())
                        .fetch()
                : readDsl.selectFrom(Podcasts.PODCASTS)
                        .orderBy(Podcasts.PODCASTS.SORT_TITLE.asc())
                        .fetch();

        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<opml version=\"1.0\">\n");
        sb.append("  <head>\n");
        sb.append("    <title>").append(escapeXml(libraryName != null && !libraryName.isBlank() ? libraryName : "Yolk Podcasts")).append("</title>\n");
        sb.append("    <dateCreated>").append(escapeXml(Instant.now().toString())).append("</dateCreated>\n");
        sb.append("  </head>\n");
        sb.append("  <body>\n");
        for (PodcastsRecord p : rows) {
            sb.append("    <outline type=\"rss\" text=\"").append(escapeXml(p.getTitle()))
                    .append("\" title=\"").append(escapeXml(p.getTitle()))
                    .append("\" xmlUrl=\"").append(escapeXml(p.getFeedUrl())).append("\"");
            if (p.getItunesPageUrl() != null && !p.getItunesPageUrl().isBlank()) {
                sb.append(" htmlUrl=\"").append(escapeXml(p.getItunesPageUrl())).append("\"");
            }
            sb.append(" />\n");
        }
        sb.append("  </body>\n");
        sb.append("</opml>\n");
        return sb.toString();
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
