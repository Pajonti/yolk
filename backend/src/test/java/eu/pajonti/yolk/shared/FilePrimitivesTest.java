package eu.pajonti.yolk.shared;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FilePrimitivesTest {

    @TempDir
    Path tempDir;

    @Test
    void formatSnifferDetectsRealFormatsAndBlocksDisguisedHtmlStubs() throws Exception {
        // Real EPUB
        Path epub = tempDir.resolve("book.epub");
        Files.write(epub, buildZip(Map.of(
                "mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8),
                "META-INF/container.xml", "<container/>".getBytes(StandardCharsets.UTF_8)
        )));
        assertThat(FormatSniffer.sniff(epub)).isEqualTo(FormatSniffer.DetectedFormat.EPUB);

        // KEPUB
        Path kepub = tempDir.resolve("book.kepub.epub");
        Files.copy(epub, kepub);
        assertThat(FormatSniffer.sniff(kepub)).isEqualTo(FormatSniffer.DetectedFormat.KEPUB);

        // CBZ disguised as .cbr
        Path fakeCbr = tempDir.resolve("manga.cbr");
        Files.write(fakeCbr, buildZip(Map.of("001.jpg", new byte[]{1, 2, 3, 4})));
        assertThat(FormatSniffer.sniff(fakeCbr)).isEqualTo(FormatSniffer.DetectedFormat.CBZ);

        // HTML error page disguised as .epub
        Path htmlStub = tempDir.resolve("broken.epub");
        Files.writeString(htmlStub, "<!DOCTYPE html><html><body>404 Not Found</body></html>");
        assertThat(FormatSniffer.sniff(htmlStub)).isEqualTo(FormatSniffer.DetectedFormat.UNKNOWN);

        // PDF
        Path pdf = tempDir.resolve("doc.pdf");
        Files.writeString(pdf, "%PDF-1.7\n%test");
        assertThat(FormatSniffer.sniff(pdf)).isEqualTo(FormatSniffer.DetectedFormat.PDF);

        // MOBI PalmDB header
        byte[] mobiBytes = new byte[80];
        System.arraycopy("BOOKMOBI".getBytes(StandardCharsets.ISO_8859_1), 0, mobiBytes, 60, 8);
        Path mobi = tempDir.resolve("book.mobi");
        Files.write(mobi, mobiBytes);
        assertThat(FormatSniffer.sniff(mobi)).isEqualTo(FormatSniffer.DetectedFormat.MOBI);
    }

    @Test
    void koreaderPartialMd5IsDeterministicAndReadsSparseBlocks() throws Exception {
        byte[] payload = new byte[10_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        Path file = tempDir.resolve("sample.epub");
        Files.write(file, payload);

        String hash1 = KoReaderPartialMd5.computePartialMd5(file);
        String hash2 = KoReaderPartialMd5.computePartialMd5(file);
        assertThat(hash1).hasSize(32).isEqualTo(hash2);
    }

    @Test
    void safeRegexMatcherExtractsNamedGroupsAndGuardsAgainstReDoS() {
        Map<String, String> groups = SafeRegexMatcher.matchNamedGroups(
                "^(?<author>.+?) - (?<title>.+?) \\((?<year>\\d{4})\\)$",
                "Frank Herbert - Dune (1965)",
                Duration.ofSeconds(2)
        );
        assertThat(groups)
                .containsEntry("author", "Frank Herbert")
                .containsEntry("title", "Dune")
                .containsEntry("year", "1965");

        // Backreference-based ReDoS defeats NFA memoization even on JDK 25; DeadlineCharSequence aborts it promptly
        assertThatThrownBy(() -> SafeRegexMatcher.matches(
                "^(a+)+\\1+b$",
                "a".repeat(28) + "!b",
                Duration.ofMillis(30)
        )).isInstanceOf(SafeRegexMatcher.RegexTimeoutException.class);
    }

    @Test
    void htmlSanitizerStripsScriptsAndKeepsSafeFormatting() {
        HtmlSanitizerService sanitizer = new HtmlSanitizerService();
        String cleaned = sanitizer.sanitizeDescription(
                "<p>Hello <b>world</b><script>alert(1)</script><img src=x onerror=alert(2)><a href=\"javascript:evil()\">x</a></p>"
        );
        assertThat(cleaned).contains("<p>Hello <b>world</b>").doesNotContain("script").doesNotContain("onerror").doesNotContain("javascript:");
    }

    private byte[] buildZip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
