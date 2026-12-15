package eu.pajonti.yolk.ingestion.extractors;

import org.w3c.dom.Document;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Hardened XML parser helper preventing XXE / SSRF / Billion Laughs attacks (REQ-13-03).
 */
public final class XmlSafeParser {

    private XmlSafeParser() {}

    public static Document parse(InputStream in) throws ParserConfigurationException, IOException, SAXException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(in);
    }

    public static Document parseBytes(byte[] bytes) throws ParserConfigurationException, IOException, SAXException {
        try {
            return parse(new ByteArrayInputStream(bytes));
        } catch (SAXException e) {
            // Fallback when an EPUB OPF/ComicInfo declares an inert <!DOCTYPE> without external entities:
            // strip DOCTYPE declaration before re-parsing safely.
            String text = new String(bytes, StandardCharsets.UTF_8)
                    .replaceFirst("(?is)<!DOCTYPE[^>]*>", "");
            return parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
