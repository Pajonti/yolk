package eu.pajonti.yolk.shared;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Deterministic Unicode NFC/NFD-invariant normalization helpers (ADR-12 normdrift guard).
 */
public final class TextNormalizer {

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{Nd}]+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern LEADING_ARTICLES = Pattern.compile("^(the|a|an|le|la|les|l'|un|une|des|der|die|das)\\s+", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private TextNormalizer() {}

    /**
     * Canonical NFC representation preserving visual characters while eliminating NFD decomposition drift.
     */
    public static String toCanonicalNfc(String input) {
        if (input == null) {
            return "";
        }
        return WHITESPACE.matcher(Normalizer.normalize(input, Normalizer.Form.NFC).trim()).replaceAll(" ");
    }

    /**
     * Accent-folded, case-folded token key invariant across NFC/NFD forms.
     */
    public static String foldForSearch(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        String decomposed = Normalizer.normalize(input, Normalizer.Form.NFKD);
        String stripped = COMBINING_MARKS.matcher(decomposed).replaceAll("");
        String cleaned = NON_ALNUM.matcher(stripped.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
        return WHITESPACE.matcher(cleaned).replaceAll(" ");
    }

    /**
     * Normalized title sort key ignoring common leading articles.
     */
    public static String titleSortKey(String title) {
        String nfc = toCanonicalNfc(title);
        String withoutArticle = LEADING_ARTICLES.matcher(nfc).replaceFirst("");
        return foldForSearch(withoutArticle.isEmpty() ? nfc : withoutArticle);
    }

    /**
     * Author sort key ("First Last" -> "Last, First") invariant across NFC/NFD forms.
     */
    public static String authorSortName(String authorName) {
        String nfc = toCanonicalNfc(authorName);
        if (nfc.isEmpty() || nfc.contains(",")) {
            return nfc;
        }
        int lastSpace = nfc.lastIndexOf(' ');
        if (lastSpace <= 0) {
            return nfc;
        }
        return nfc.substring(lastSpace + 1) + ", " + nfc.substring(0, lastSpace);
    }
}
