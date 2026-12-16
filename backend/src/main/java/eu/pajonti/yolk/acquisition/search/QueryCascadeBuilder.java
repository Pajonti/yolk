package eu.pajonti.yolk.acquisition.search;

import eu.pajonti.yolk.shared.TextNormalizer;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 4-level fallback search query cascade for Newznab/Torznab book & audiobook indexers:
 * 1) Exact ISBN-13 / ISBN-10 / ASIN
 * 2) Normalized & transliterated Title + Author
 * 3) Spelled-out number & volume marker folding (one<->1, deux<->2, Tome/Book/Vol./#)
 * 4) French/Italian elided article expansion/stripping (L', D', Dell', Un', Qu')
 */
public final class QueryCascadeBuilder {

    public record SearchQueryVariant(int level, String strategy, String query, String isbn, String author, String title) {}

    private static final Pattern ELIDED_PREFIX = Pattern.compile("(?iu)\\b(l|d|dell|dall|nell|sull|all|un|qu)['’](?=\\p{L})");
    private static final Pattern VOLUME_MARKER = Pattern.compile("(?iu)\\b(?:tome|vol(?:ume)?|book|livre|part(?:ie)?|band|nr|no|#)\\.?\\s*(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|un|deux|trois|quatre|cinq|six|sept|huit|neuf|dix)\\b");

    private static final Map<String, String> WORD_TO_DIGIT = Map.ofEntries(
            Map.entry("one", "1"), Map.entry("two", "2"), Map.entry("three", "3"),
            Map.entry("four", "4"), Map.entry("five", "5"), Map.entry("six", "6"),
            Map.entry("seven", "7"), Map.entry("eight", "8"), Map.entry("nine", "9"), Map.entry("ten", "10"),
            Map.entry("first", "1"), Map.entry("second", "2"), Map.entry("third", "3"),
            Map.entry("un", "1"), Map.entry("une", "1"), Map.entry("deux", "2"), Map.entry("trois", "3"),
            Map.entry("quatre", "4"), Map.entry("cinq", "5"), Map.entry("sept", "7"),
            Map.entry("huit", "8"), Map.entry("neuf", "9"), Map.entry("dix", "10")
    );

    private static final Map<String, String> DIGIT_TO_WORD = Map.of(
            "1", "one", "2", "two", "3", "three", "4", "four", "5", "five",
            "6", "six", "7", "seven", "8", "eight", "9", "nine", "10", "ten"
    );

    private QueryCascadeBuilder() {}

    public static List<SearchQueryVariant> buildCascade(String title, String author, Collection<String> identifiers) {
        List<SearchQueryVariant> variants = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        String cleanTitle = title == null ? "" : TextNormalizer.toCanonicalNfc(title);
        String cleanAuthor = author == null ? "" : TextNormalizer.toCanonicalNfc(author);
        String authorSurname = extractSurname(cleanAuthor);

        // Level 1: Exact ISBN / ASIN identifiers
        if (identifiers != null) {
            for (String rawId : identifiers) {
                if (rawId == null || rawId.isBlank()) continue;
                String compact = rawId.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
                if (compact.matches("\\d{13}|\\d{9}[0-9X]|B0[A-Z0-9]{8}")) {
                    if (seen.add("L1:" + compact)) {
                        variants.add(new SearchQueryVariant(1, "EXACT_IDENTIFIER", compact, compact, null, null));
                    }
                }
            }
        }

        // Level 2: Accent-folded / transliterated Title + Author
        String foldedTitle = TextNormalizer.foldForSearch(stripSubtitle(cleanTitle));
        String foldedAuthor = TextNormalizer.foldForSearch(cleanAuthor);
        String foldedSurname = TextNormalizer.foldForSearch(authorSurname);

        addQuery(variants, seen, 2, "NORMALIZED_TITLE_AUTHOR", joinNonBlank(foldedTitle, foldedAuthor), foldedAuthor, foldedTitle);
        if (!foldedSurname.equals(foldedAuthor)) {
            addQuery(variants, seen, 2, "NORMALIZED_TITLE_SURNAME", joinNonBlank(foldedTitle, foldedSurname), foldedSurname, foldedTitle);
        }

        // Level 3: Spelled-out number & volume marker folding
        String numberFolded = foldNumbersAndVolumes(cleanTitle);
        if (!numberFolded.isBlank() && !numberFolded.equals(foldedTitle)) {
            addQuery(variants, seen, 3, "NUMBER_VOLUME_FOLD", joinNonBlank(numberFolded, foldedSurname), foldedSurname, numberFolded);
        }
        String reversedDigits = expandSingleDigitToWord(foldedTitle);
        if (!reversedDigits.isBlank() && !reversedDigits.equals(foldedTitle)) {
            addQuery(variants, seen, 3, "DIGIT_TO_WORD", joinNonBlank(reversedDigits, foldedSurname), foldedSurname, reversedDigits);
        }

        // Level 4: French / Italian elided article variants (L'Étranger -> L Etranger / Etranger)
        if (ELIDED_PREFIX.matcher(cleanTitle).find()) {
            String strippedElision = TextNormalizer.foldForSearch(ELIDED_PREFIX.matcher(cleanTitle).replaceAll(" "));
            String spacedElision = TextNormalizer.foldForSearch(cleanTitle.replace('\'', ' ').replace('’', ' '));
            addQuery(variants, seen, 4, "ELIDED_ARTICLE_STRIPPED", joinNonBlank(strippedElision, foldedSurname), foldedSurname, strippedElision);
            addQuery(variants, seen, 4, "ELIDED_ARTICLE_SPACED", joinNonBlank(spacedElision, foldedSurname), foldedSurname, spacedElision);
        }

        // Always keep a final title-only fallback if author is present
        if (!foldedTitle.isBlank()) {
            addQuery(variants, seen, 4, "TITLE_ONLY_FALLBACK", foldedTitle, null, foldedTitle);
        }

        return variants;
    }

    public static String foldNumbersAndVolumes(String input) {
        if (input == null || input.isBlank()) return "";
        String base = stripSubtitle(input);
        Matcher vm = VOLUME_MARKER.matcher(base);
        StringBuilder sb = new StringBuilder();
        while (vm.find()) {
            String token = vm.group(1).toLowerCase(Locale.ROOT);
            String num = WORD_TO_DIGIT.getOrDefault(token, token);
            vm.appendReplacement(sb, Matcher.quoteReplacement(" " + num + " "));
        }
        vm.appendTail(sb);

        String[] tokens = TextNormalizer.foldForSearch(sb.toString()).split("\\s+");
        List<String> out = new ArrayList<>(tokens.length);
        for (String tok : tokens) {
            if (tok.isEmpty()) continue;
            out.add(WORD_TO_DIGIT.getOrDefault(tok, tok));
        }
        return String.join(" ", out);
    }

    private static String expandSingleDigitToWord(String folded) {
        String[] tokens = folded.split("\\s+");
        boolean changed = false;
        List<String> out = new ArrayList<>(tokens.length);
        for (String tok : tokens) {
            String mapped = DIGIT_TO_WORD.get(tok);
            if (mapped != null) {
                out.add(mapped);
                changed = true;
            } else {
                out.add(tok);
            }
        }
        return changed ? String.join(" ", out) : "";
    }

    private static void addQuery(List<SearchQueryVariant> list, Set<String> seen, int level, String strategy, String q, String author, String title) {
        String trimmed = q == null ? "" : q.trim().replaceAll("\\s+", " ");
        if (!trimmed.isBlank() && seen.add(trimmed)) {
            list.add(new SearchQueryVariant(level, strategy, trimmed, null, author, title));
        }
    }

    private static String stripSubtitle(String title) {
        int colon = title.indexOf(':');
        if (colon > 2) {
            return title.substring(0, colon).trim();
        }
        return title;
    }

    private static String extractSurname(String author) {
        if (author == null || author.isBlank()) return "";
        if (author.contains(",")) {
            return author.substring(0, author.indexOf(',')).trim();
        }
        String[] parts = author.trim().split("\\s+");
        return parts[parts.length - 1];
    }

    private static String joinNonBlank(String a, String b) {
        if (a == null || a.isBlank()) return b == null ? "" : b.trim();
        if (b == null || b.isBlank()) return a.trim();
        return a.trim() + " " + b.trim();
    }
}
