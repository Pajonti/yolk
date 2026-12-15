package eu.pajonti.yolk.shared;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unicode NFC/NFD invariance tests (ADR-12 normdrift guard).
 */
class TextNormalizerTest {

    private static final List<String> SAMPLES = List.of(
            "L'Étranger — Albert Camus",
            "Les Misérables",
            "Über die Seele — Søren Kierkegaard",
            "François-René de Chateaubriand",
            "Café crème naïve résumé",
            "日本語テスト がぎぐげご"
    );

    @Test
    void canonicalNfcIsInvariantAcrossNfcAndNfd() {
        for (String sample : SAMPLES) {
            String nfc = Normalizer.normalize(sample, Normalizer.Form.NFC);
            String nfd = Normalizer.normalize(sample, Normalizer.Form.NFD);
            assertThat(TextNormalizer.toCanonicalNfc(nfc))
                    .isEqualTo(TextNormalizer.toCanonicalNfc(nfd));
        }
    }

    @Test
    void foldForSearchIsInvariantAndStripsDiacritics() {
        for (String sample : SAMPLES) {
            String nfc = Normalizer.normalize(sample, Normalizer.Form.NFC);
            String nfd = Normalizer.normalize(sample, Normalizer.Form.NFD);
            assertThat(TextNormalizer.foldForSearch(nfc))
                    .isEqualTo(TextNormalizer.foldForSearch(nfd));
        }
        assertThat(TextNormalizer.foldForSearch("Édition spéciale : L'Été")).isEqualTo("edition speciale l ete");
    }

    @Test
    void titleSortKeyStripsLeadingArticles() {
        assertThat(TextNormalizer.titleSortKey("The Lord of the Rings")).isEqualTo("lord of the rings");
        assertThat(TextNormalizer.titleSortKey("Les Misérables")).isEqualTo("miserables");
        assertThat(TextNormalizer.titleSortKey("L'Étranger")).isEqualTo("l etranger");
    }

    @Test
    void authorSortNameIsInvariantAcrossForms() {
        String nfc = Normalizer.normalize("René Goscinny", Normalizer.Form.NFC);
        String nfd = Normalizer.normalize("René Goscinny", Normalizer.Form.NFD);
        assertThat(TextNormalizer.authorSortName(nfc)).isEqualTo("Goscinny, René");
        assertThat(TextNormalizer.authorSortName(nfd)).isEqualTo("Goscinny, René");
        assertThat(TextNormalizer.authorSortName("Tolkien, J. R. R.")).isEqualTo("Tolkien, J. R. R.");
    }
}
