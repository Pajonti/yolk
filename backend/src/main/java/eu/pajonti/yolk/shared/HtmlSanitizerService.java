package eu.pajonti.yolk.shared;

import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;
import org.springframework.stereotype.Service;

/**
 * Sanitizes rich HTML book descriptions from EPUB/external metadata providers (REQ-13-03).
 */
@Service
public class HtmlSanitizerService {

    private static final PolicyFactory DESCRIPTION_POLICY = new HtmlPolicyBuilder()
            .allowElements("p", "br", "b", "strong", "i", "em", "u", "s", "ul", "ol", "li", "blockquote", "h3", "h4", "hr", "a")
            .allowUrlProtocols("http", "https")
            .allowAttributes("href").onElements("a")
            .requireRelNofollowOnLinks()
            .toFactory();

    public String sanitizeDescription(String rawHtml) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return null;
        }
        String cleaned = DESCRIPTION_POLICY.sanitize(rawHtml).trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    public String stripToPlainText(String rawHtml) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return "";
        }
        return rawHtml.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
    }
}
