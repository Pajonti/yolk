package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.HtmlSanitizerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.StringJoiner;

/**
 * FictionBook 2.0 (FB2) XML metadata & embedded base64 cover extractor.
 */
@Component
public class Fb2Extractor {

    private static final Logger log = LoggerFactory.getLogger(Fb2Extractor.class);

    private final HtmlSanitizerService sanitizer;

    public Fb2Extractor(HtmlSanitizerService sanitizer) {
        this.sanitizer = sanitizer;
    }

    public ExtractedMetadata extract(Path fb2Path) {
        ExtractedMetadata meta = new ExtractedMetadata();
        try {
            byte[] bytes = Files.readAllBytes(fb2Path);
            Document doc = XmlSafeParser.parseBytes(bytes);

            NodeList titleInfos = doc.getElementsByTagNameNS("*", "title-info");
            if (titleInfos.getLength() > 0 && titleInfos.item(0) instanceof Element ti) {
                meta.setTitle(firstChildText(ti, "book-title"));
                meta.setLanguage(firstChildText(ti, "lang"));
                meta.setPublishedDate(firstChildText(ti, "date"));

                String annotation = firstChildText(ti, "annotation");
                if (annotation != null) {
                    meta.setDescription(sanitizer.sanitizeDescription(annotation));
                }

                NodeList authors = ti.getElementsByTagNameNS("*", "author");
                for (int i = 0; i < authors.getLength(); i++) {
                    if (authors.item(i) instanceof Element ae) {
                        StringJoiner sj = new StringJoiner(" ");
                        addIfPresent(sj, firstChildText(ae, "first-name"));
                        addIfPresent(sj, firstChildText(ae, "middle-name"));
                        addIfPresent(sj, firstChildText(ae, "last-name"));
                        String full = sj.toString().trim();
                        if (full.isEmpty()) full = firstChildText(ae, "nickname");
                        meta.addAuthor(full);
                    }
                }

                NodeList genres = ti.getElementsByTagNameNS("*", "genre");
                for (int i = 0; i < genres.getLength(); i++) {
                    meta.addCategory(genres.item(i).getTextContent());
                }

                NodeList sequences = ti.getElementsByTagNameNS("*", "sequence");
                if (sequences.getLength() > 0 && sequences.item(0) instanceof Element seq) {
                    meta.setSeriesName(seq.getAttribute("name"));
                    meta.setSeriesPositionStr(seq.getAttribute("number"));
                }

                // Cover image href -> <binary id="...">
                String coverRef = null;
                NodeList coverpages = ti.getElementsByTagNameNS("*", "coverpage");
                if (coverpages.getLength() > 0 && coverpages.item(0) instanceof Element cp) {
                    NodeList imgs = cp.getElementsByTagNameNS("*", "image");
                    if (imgs.getLength() > 0 && imgs.item(0) instanceof Element img) {
                        String href = img.getAttributeNS("http://www.w3.org/1999/xlink", "href");
                        if (href == null || href.isBlank()) {
                            href = img.getAttribute("l:href");
                        }
                        if (href != null && href.startsWith("#")) {
                            coverRef = href.substring(1);
                        }
                    }
                }
                if (coverRef != null) {
                    NodeList binaries = doc.getElementsByTagNameNS("*", "binary");
                    for (int i = 0; i < binaries.getLength(); i++) {
                        if (binaries.item(i) instanceof Element bin && coverRef.equals(bin.getAttribute("id"))) {
                            String b64 = bin.getTextContent().replaceAll("\\s+", "");
                            meta.setCoverBytes(Base64.getDecoder().decode(b64));
                            break;
                        }
                    }
                }
            }

            NodeList pubInfos = doc.getElementsByTagNameNS("*", "publish-info");
            if (pubInfos.getLength() > 0 && pubInfos.item(0) instanceof Element pi) {
                meta.setPublisher(firstChildText(pi, "publisher"));
                ExtractedMetadata.addIdentifier(meta, firstChildText(pi, "isbn"));
                if (meta.getPublishedDate() == null) {
                    meta.setPublishedDate(firstChildText(pi, "year"));
                }
            }
        } catch (Exception e) {
            log.debug("FB2 extraction warning for {}: {}", fb2Path.getFileName(), e.getMessage());
        }
        return meta;
    }

    private String firstChildText(Element parent, String localName) {
        NodeList list = parent.getElementsByTagNameNS("*", localName);
        if (list.getLength() > 0) {
            String t = list.item(0).getTextContent();
            return t == null || t.isBlank() ? null : t.trim();
        }
        return null;
    }

    private void addIfPresent(StringJoiner sj, String v) {
        if (v != null && !v.isBlank()) sj.add(v.trim());
    }
}
