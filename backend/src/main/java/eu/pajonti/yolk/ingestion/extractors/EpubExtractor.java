package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.HtmlSanitizerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Native Java EPUB/KEPUB extractor (OPF 2/3, calibre:*, belongs-to-collection, fixed-layout & cover).
 */
@Component
public class EpubExtractor {

    private static final Logger log = LoggerFactory.getLogger(EpubExtractor.class);
    private static final int MAX_COVER_BYTES = 15 * 1024 * 1024;

    private final HtmlSanitizerService sanitizer;

    public EpubExtractor(HtmlSanitizerService sanitizer) {
        this.sanitizer = sanitizer;
    }

    public ExtractedMetadata extract(Path epubPath) {
        ExtractedMetadata meta = new ExtractedMetadata();
        try (ZipFile zip = new ZipFile(epubPath.toFile())) {
            String opfPath = locateOpfPath(zip);
            if (opfPath == null) {
                return meta;
            }
            ZipEntry opfEntry = zip.getEntry(opfPath);
            if (opfEntry == null) {
                return meta;
            }

            byte[] opfBytes;
            try (InputStream in = zip.getInputStream(opfEntry)) {
                opfBytes = in.readNBytes(2 * 1024 * 1024);
            }
            Document opfDoc = XmlSafeParser.parseBytes(opfBytes);
            String baseDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
            parseOpfDocument(opfDoc, meta, zip, baseDir);
        } catch (Exception e) {
            log.debug("EPUB metadata extraction warning for {}: {}", epubPath.getFileName(), e.getMessage());
        }
        return meta;
    }

    public void parseOpfBytes(byte[] opfBytes, ExtractedMetadata meta) {
        try {
            Document doc = XmlSafeParser.parseBytes(opfBytes);
            parseOpfDocument(doc, meta, null, "");
        } catch (Exception e) {
            log.debug("OPF parse warning: {}", e.getMessage());
        }
    }

    public String locateOpfPath(ZipFile zip) {
        ZipEntry container = zip.getEntry("META-INF/container.xml");
        if (container != null) {
            try (InputStream in = zip.getInputStream(container)) {
                Document doc = XmlSafeParser.parseBytes(in.readNBytes(512 * 1024));
                NodeList rootfiles = doc.getElementsByTagNameNS("*", "rootfile");
                if (rootfiles.getLength() > 0 && rootfiles.item(0) instanceof Element el) {
                    String fp = el.getAttribute("full-path");
                    if (fp != null && !fp.isBlank()) {
                        return fp.replaceFirst("^/+", "");
                    }
                }
            } catch (Exception ignored) {
                // Fallback to scanning ZIP for *.opf
            }
        }
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (name.toLowerCase().endsWith(".opf")) {
                return name;
            }
        }
        return null;
    }

    private void parseOpfDocument(Document doc, ExtractedMetadata meta, ZipFile zip, String baseDir) {
        NodeList titles = doc.getElementsByTagNameNS("*", "title");
        if (titles.getLength() > 0) {
            meta.setTitle(titles.item(0).getTextContent());
        }
        NodeList creators = doc.getElementsByTagNameNS("*", "creator");
        for (int i = 0; i < creators.getLength(); i++) {
            meta.addAuthor(creators.item(i).getTextContent());
        }
        NodeList descriptions = doc.getElementsByTagNameNS("*", "description");
        if (descriptions.getLength() > 0) {
            meta.setDescription(sanitizer.sanitizeDescription(descriptions.item(0).getTextContent()));
        }
        NodeList publishers = doc.getElementsByTagNameNS("*", "publisher");
        if (publishers.getLength() > 0) {
            meta.setPublisher(publishers.item(0).getTextContent());
        }
        NodeList dates = doc.getElementsByTagNameNS("*", "date");
        if (dates.getLength() > 0) {
            meta.setPublishedDate(dates.item(0).getTextContent());
        }
        NodeList languages = doc.getElementsByTagNameNS("*", "language");
        if (languages.getLength() > 0) {
            meta.setLanguage(languages.item(0).getTextContent());
        }
        NodeList subjects = doc.getElementsByTagNameNS("*", "subject");
        for (int i = 0; i < subjects.getLength(); i++) {
            meta.addCategory(subjects.item(i).getTextContent());
        }
        NodeList identifiers = doc.getElementsByTagNameNS("*", "identifier");
        for (int i = 0; i < identifiers.getLength(); i++) {
            ExtractedMetadata.addIdentifier(meta, identifiers.item(i).getTextContent());
        }

        // OPF2 & OPF3 <meta> elements: calibre:series, belongs-to-collection, group-position, rendition:layout, cover
        String coverId = null;
        NodeList metas = doc.getElementsByTagNameNS("*", "meta");
        for (int i = 0; i < metas.getLength(); i++) {
            if (!(metas.item(i) instanceof Element el)) continue;
            String name = el.getAttribute("name");
            String content = el.getAttribute("content");
            String property = el.getAttribute("property");
            String text = el.getTextContent() == null ? "" : el.getTextContent().trim();

            if ("calibre:series".equalsIgnoreCase(name) && !content.isBlank()) {
                meta.setSeriesName(content);
            } else if ("calibre:series_index".equalsIgnoreCase(name) && !content.isBlank()) {
                meta.setSeriesPositionStr(content);
            } else if ("cover".equalsIgnoreCase(name) && !content.isBlank()) {
                coverId = content;
            } else if ("belongs-to-collection".equalsIgnoreCase(property) && !text.isBlank()) {
                if (meta.getSeriesName() == null) meta.setSeriesName(text);
            } else if ("group-position".equalsIgnoreCase(property) && !text.isBlank()) {
                if (meta.getSeriesPositionStr() == null) meta.setSeriesPositionStr(text);
            } else if ("rendition:layout".equalsIgnoreCase(property) && "pre-paginated".equalsIgnoreCase(text)) {
                meta.setFixedLayout(true);
            }
        }

        if (zip == null) {
            return;
        }

        // Manifest lookup for cover image
        Map<String, String> idToHref = new HashMap<>();
        String coverHref = null;
        NodeList items = doc.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < items.getLength(); i++) {
            if (!(items.item(i) instanceof Element el)) continue;
            String id = el.getAttribute("id");
            String href = el.getAttribute("href");
            String props = el.getAttribute("properties");
            String mediaType = el.getAttribute("media-type");
            if (!id.isBlank() && !href.isBlank()) {
                idToHref.put(id, href);
            }
            if (props != null && props.contains("cover-image") && !href.isBlank()) {
                coverHref = href;
            } else if (coverHref == null && mediaType != null && mediaType.startsWith("image/")
                    && (id.toLowerCase().contains("cover") || href.toLowerCase().contains("cover"))) {
                coverHref = href;
            }
        }
        if (coverId != null && idToHref.containsKey(coverId)) {
            coverHref = idToHref.get(coverId);
        }

        if (coverHref != null) {
            String resolved = resolveZipRelative(baseDir, coverHref);
            ZipEntry entry = zip.getEntry(resolved);
            if (entry == null) {
                entry = zip.getEntry(coverHref.replaceFirst("^/+", ""));
            }
            if (entry != null) {
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] bytes = in.readNBytes(MAX_COVER_BYTES);
                    if (bytes.length > 0) {
                        meta.setCoverBytes(bytes);
                    }
                } catch (Exception ignored) {
                    // Ignore unreadable cover entry
                }
            }
        }
    }

    private String resolveZipRelative(String baseDir, String href) {
        String cleanHref = href.contains("#") ? href.substring(0, href.indexOf('#')) : href;
        String combined = baseDir + cleanHref;
        Path normalized = Path.of(combined).normalize();
        return normalized.toString().replace('\\', '/').replaceFirst("^/+", "");
    }
}
