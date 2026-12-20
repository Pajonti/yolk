package eu.pajonti.yolk.protocols.bridge;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import net.coobird.thumbnailator.Thumbnails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * On-the-fly EPUB -> KEPUB (using kepubify CLI when installed, with clean-room Java koboSpan fallback)
 * and CBZ/CBR/CB7 -> EPUB3 Fixed-Layout -> KEPUB converter with disk caching and automatic kobo_span_maps indexing.
 */
@Service
public class KepubConverterService {

    private static final Logger log = LoggerFactory.getLogger(KepubConverterService.class);
    private static final Set<String> IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "webp", "gif", "bmp");
    private static final Pattern PARAGRAPH_WRAP = Pattern.compile("(<p\\b[^>]*>)(.*?)(</p>)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final YolkProperties properties;
    private final EpubSpineAnalyzer spineAnalyzer;

    public KepubConverterService(YolkProperties properties, EpubSpineAnalyzer spineAnalyzer) {
        this.properties = properties;
        this.spineAnalyzer = spineAnalyzer;
    }

    public record KepubConversionResult(
            Path kepubPath,
            boolean usedKepubifyCli,
            boolean fixedLayout,
            EpubSpineAnalyzer.BookSpanMap spanMap
    ) {}

    public KepubConversionResult convertOrGetCached(MediaFilesRecord mf, Path sourceFile, String title, int cbxJpegQuality) throws IOException {
        String sha = KoReaderPartialMd5.computeSha256(sourceFile);
        Path cacheDir = properties.configPath().resolve("cache/kepub");
        Files.createDirectories(cacheDir);
        Path cached = cacheDir.resolve(mf.getId() + "-" + sha.substring(0, 16) + "-q" + cbxJpegQuality + ".kepub.epub");

        String type = mf.getFileType() == null ? "EPUB" : mf.getFileType().toUpperCase(Locale.ROOT);
        boolean isComic = Set.of("CBZ", "CBR", "CB7", "CBT").contains(type);

        if (Files.isRegularFile(cached)) {
            var spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), cached);
            return new KepubConversionResult(cached, isKepubifyAvailable(), isComic || mf.getIsFixedLayout() == 1, spanMap);
        }

        Path workingEpub = sourceFile;
        Path tempEpub = null;
        try {
            if (isComic) {
                tempEpub = Files.createTempFile("yolk-cbx-epub-", ".epub");
                buildFixedLayoutEpubFromCbx(sourceFile, tempEpub, title, Math.clamp(cbxJpegQuality, 40, 100));
                workingEpub = tempEpub;
            }

            boolean usedCli = false;
            Path tempOut = cacheDir.resolve(".tmp-" + UUID.randomUUID() + ".kepub.epub");
            try {
                if (isKepubifyAvailable() && runKepubify(workingEpub, tempOut)) {
                    usedCli = true;
                } else {
                    injectKoboSpansPureJava(workingEpub, tempOut);
                }
                Files.move(tempOut, cached, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempOut);
            }

            var spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), cached);
            return new KepubConversionResult(cached, usedCli, isComic || mf.getIsFixedLayout() == 1, spanMap);
        } finally {
            if (tempEpub != null) {
                Files.deleteIfExists(tempEpub);
            }
        }
    }

    public boolean isKepubifyAvailable() {
        try {
            Process p = new ProcessBuilder("kepubify", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean runKepubify(Path inputEpub, Path outputKepub) {
        try {
            Process p = new ProcessBuilder(
                    "kepubify", "-u", "-o", outputKepub.toAbsolutePath().toString(), inputEpub.toAbsolutePath().toString()
            ).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean ok = p.waitFor(5, TimeUnit.MINUTES) && p.exitValue() == 0 && Files.isRegularFile(outputKepub);
            if (!ok) {
                log.warn("kepubify failed (exit={}): {}", p.exitValue(), out.trim());
            }
            return ok;
        } catch (Exception e) {
            log.debug("kepubify unavailable: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Clean-room pure-Java Kobo span injector ensuring valid .kepub.epub even when kepubify CLI is absent.
     */
    private void injectKoboSpansPureJava(Path sourceEpub, Path targetKepub) throws IOException {
        try (ZipFile inZip = new ZipFile(sourceEpub.toFile());
             ZipOutputStream outZip = new ZipOutputStream(Files.newOutputStream(targetKepub))) {
            // Write uncompressed mimetype first per EPUB OCF spec
            writeStoredEntry(outZip, "mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));

            Enumeration<? extends ZipEntry> en = inZip.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if ("mimetype".equals(ze.getName()) || ze.isDirectory()) continue;
                byte[] bytes;
                try (InputStream is = inZip.getInputStream(ze)) {
                    bytes = is.readAllBytes();
                }
                String lower = ze.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) {
                    String html = new String(bytes, StandardCharsets.UTF_8);
                    if (!html.contains("class=\"koboSpan\"")) {
                        html = wrapParagraphsWithKoboSpans(html);
                        bytes = html.getBytes(StandardCharsets.UTF_8);
                    }
                }
                ZipEntry next = new ZipEntry(ze.getName());
                outZip.putNextEntry(next);
                outZip.write(bytes);
                outZip.closeEntry();
            }
        }
    }

    private String wrapParagraphsWithKoboSpans(String html) {
        Matcher m = PARAGRAPH_WRAP.matcher(html);
        StringBuilder sb = new StringBuilder();
        int pIdx = 0;
        while (m.find()) {
            pIdx++;
            String open = m.group(1);
            String inner = m.group(2);
            String close = m.group(3);
            String wrapped = open + "<span class=\"koboSpan\" id=\"kobo." + pIdx + ".1\">" + inner + "</span>" + close;
            m.appendReplacement(sb, Matcher.quoteReplacement(wrapped));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Converts CBZ comic archive into an EPUB 3 Fixed-Layout (EPUB3FL) with JPEG compression for Kobo devices.
     */
    private void buildFixedLayoutEpubFromCbx(Path cbxFile, Path outEpub, String title, int jpegQuality) throws IOException {
        List<byte[]> pages = new ArrayList<>();
        try (ZipFile zip = new ZipFile(cbxFile.toFile())) {
            List<ZipEntry> imgEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) continue;
                String name = ze.getName().toLowerCase(Locale.ROOT);
                int dot = name.lastIndexOf('.');
                if (dot > 0 && IMAGE_EXTS.contains(name.substring(dot + 1))) {
                    imgEntries.add(ze);
                }
            }
            imgEntries.sort(Comparator.comparing(ZipEntry::getName));
            for (ZipEntry ze : imgEntries) {
                try (InputStream is = zip.getInputStream(ze)) {
                    BufferedImage img = ImageIO.read(is);
                    if (img == null) continue;
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    Thumbnails.of(img)
                            .scale(1.0)
                            .outputFormat("jpg")
                            .outputQuality(jpegQuality / 100.0f)
                            .toOutputStream(baos);
                    pages.add(baos.toByteArray());
                }
            }
        }
        if (pages.isEmpty()) {
            throw new IOException("Comic archive contains no decodable images");
        }

        String safeTitle = (title == null || title.isBlank()) ? "Comic" : title.replace("&", "&amp;").replace("<", "&lt;");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outEpub))) {
            writeStoredEntry(zos, "mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            writeUtf8Entry(zos, "META-INF/container.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            for (int i = 0; i < pages.size(); i++) {
                String imgName = String.format(Locale.ROOT, "images/p%04d.jpg", i + 1);
                String xhtmlName = String.format(Locale.ROOT, "p%04d.xhtml", i + 1);
                writeBytesEntry(zos, "OEBPS/" + imgName, pages.get(i));
                writeUtf8Entry(zos, "OEBPS/" + xhtmlName, """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Page %d</title>
                        <meta name="viewport" content="width=1200, height=1800"/></head>
                        <body style="margin:0;padding:0;text-align:center;"><p><span class="koboSpan" id="kobo.1.1"><img src="%s" style="max-width:100%%;max-height:100%%;" alt=""/></span></p></body></html>
                        """.formatted(i + 1, imgName));
                manifest.append("    <item id=\"img").append(i + 1).append("\" href=\"").append(imgName).append("\" media-type=\"image/jpeg\"/>\n");
                manifest.append("    <item id=\"p").append(i + 1).append("\" href=\"").append(xhtmlName).append("\" media-type=\"application/xhtml+xml\"/>\n");
                spine.append("    <itemref idref=\"p").append(i + 1).append("\"/>\n");
            }

            writeUtf8Entry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:%s</dc:identifier>
                        <dc:title>%s</dc:title>
                        <dc:language>en</dc:language>
                        <meta property="rendition:layout">pre-paginated</meta>
                      </metadata>
                      <manifest>
                    %s  </manifest>
                      <spine>
                    %s  </spine>
                    </package>
                    """.formatted(UUID.randomUUID(), safeTitle, manifest, spine));
        }
    }

    private static void writeStoredEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setMethod(ZipEntry.STORED);
        e.setSize(data.length);
        e.setCompressedSize(data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    private static void writeUtf8Entry(ZipOutputStream zos, String name, String content) throws IOException {
        writeBytesEntry(zos, name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }
}
