package eu.pajonti.yolk.shared;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Magic-bytes format detector (REQ-03-01) prioritizing file headers over extensions
 * and guarding against disguised HTML error stubs.
 */
public final class FormatSniffer {

    public enum MediaSlot {
        EBOOK, COMIC, AUDIOBOOK, UNKNOWN
    }

    public enum DetectedFormat {
        EPUB("epub", MediaSlot.EBOOK),
        KEPUB("kepub.epub", MediaSlot.EBOOK),
        PDF("pdf", MediaSlot.EBOOK),
        MOBI("mobi", MediaSlot.EBOOK),
        AZW3("azw3", MediaSlot.EBOOK),
        FB2("fb2", MediaSlot.EBOOK),
        TXT("txt", MediaSlot.EBOOK),
        CBZ("cbz", MediaSlot.COMIC),
        CBR("cbr", MediaSlot.COMIC),
        CB7("cb7", MediaSlot.COMIC),
        CBT("cbt", MediaSlot.COMIC),
        M4B("m4b", MediaSlot.AUDIOBOOK),
        M4A("m4a", MediaSlot.AUDIOBOOK),
        MP3("mp3", MediaSlot.AUDIOBOOK),
        FLAC("flac", MediaSlot.AUDIOBOOK),
        OPUS("opus", MediaSlot.AUDIOBOOK),
        OGG("ogg", MediaSlot.AUDIOBOOK),
        WAV("wav", MediaSlot.AUDIOBOOK),
        UNKNOWN("", MediaSlot.UNKNOWN);

        private final String canonicalExtension;
        private final MediaSlot slot;

        DetectedFormat(String canonicalExtension, MediaSlot slot) {
            this.canonicalExtension = canonicalExtension;
            this.slot = slot;
        }

        public String canonicalExtension() {
            return canonicalExtension;
        }

        public MediaSlot slot() {
            return slot;
        }
    }

    private static final Set<String> AUDIO_EXTS = Set.of(
            "m4b", "m4a", "mp3", "flac", "opus", "ogg", "oga", "wav", "aac", "mp4", "wma", "aiff", "aif", "webm", "mka"
    );
    private static final Set<String> COMIC_EXTS = Set.of("cbz", "cbr", "cb7", "cbt", "cbc");

    private FormatSniffer() {}

    public static String extractExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".kepub.epub")) {
            return "kepub.epub";
        }
        int dot = lower.lastIndexOf('.');
        return (dot >= 0 && dot < lower.length() - 1) ? lower.substring(dot + 1) : "";
    }

    public static boolean isSupportedExtension(String fileName) {
        String ext = extractExtension(fileName);
        return Set.of(
                "epub", "kepub.epub", "kepub", "pdf", "mobi", "azw", "azw3", "fb2", "txt",
                "cbz", "cbr", "cb7", "cbt",
                "m4b", "m4a", "mp3", "flac", "opus", "ogg", "oga", "wav", "aac", "mp4"
        ).contains(ext);
    }

    public static DetectedFormat sniff(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return DetectedFormat.UNKNOWN;
        }
        long size = Files.size(file);
        if (size == 0) {
            return DetectedFormat.UNKNOWN;
        }

        byte[] header = new byte[(int) Math.min(512, size)];
        try (InputStream in = Files.newInputStream(file)) {
            int read = in.readNBytes(header, 0, header.length);
            if (read <= 0) {
                return DetectedFormat.UNKNOWN;
            }
        }

        String fileName = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String ext = extractExtension(fileName);

        // Reject HTML error pages disguised as binary ebooks/comics/audio
        String asciiHead = new String(header, StandardCharsets.ISO_8859_1).trim().toLowerCase(Locale.ROOT);
        if ((asciiHead.startsWith("<!doctype html") || asciiHead.startsWith("<html"))
                && !ext.equals("html") && !ext.equals("htm") && !ext.equals("txt")) {
            return DetectedFormat.UNKNOWN;
        }

        // PDF: %PDF-
        if (startsWith(header, '%', 'P', 'D', 'F', '-')) {
            return DetectedFormat.PDF;
        }

        // RAR4 / RAR5: Rar!\x1A\x07
        if (header.length >= 6
                && header[0] == 'R' && header[1] == 'a' && header[2] == 'r' && header[3] == '!'
                && header[4] == 0x1A && header[5] == 0x07) {
            return DetectedFormat.CBR;
        }

        // 7-Zip: 37 7A BC AF 27 1C
        if (header.length >= 6
                && (header[0] & 0xFF) == 0x37 && (header[1] & 0xFF) == 0x7A
                && (header[2] & 0xFF) == 0xBC && (header[3] & 0xFF) == 0xAF
                && (header[4] & 0xFF) == 0x27 && (header[5] & 0xFF) == 0x1C) {
            return DetectedFormat.CB7;
        }

        // TAR: "ustar" at offset 257
        if (header.length >= 263
                && header[257] == 'u' && header[258] == 's' && header[259] == 't'
                && header[260] == 'a' && header[261] == 'r') {
            return DetectedFormat.CBT;
        }

        // ZIP: PK\x03\x04 (distinguish EPUB / KEPUB vs CBZ)
        if (header.length >= 4 && header[0] == 'P' && header[1] == 'K' && header[2] == 0x03 && header[3] == 0x04) {
            return classifyZip(file, fileName, ext);
        }

        // MOBI / AZW / AZW3: PalmDB identifier "BOOKMOBI" or "TEXtREAd" at offset 60
        if (header.length >= 68) {
            String palmType = new String(header, 60, 8, StandardCharsets.ISO_8859_1);
            if ("BOOKMOBI".equals(palmType) || "TEXtREAd".equals(palmType)) {
                return ext.equals("azw3") ? DetectedFormat.AZW3 : DetectedFormat.MOBI;
            }
        }

        // FictionBook 2.0 XML
        if (asciiHead.contains("<fictionbook")) {
            return DetectedFormat.FB2;
        }

        // Audio formats
        if (startsWith(header, 'f', 'L', 'a', 'C')) {
            return DetectedFormat.FLAC;
        }
        if (startsWith(header, 'O', 'g', 'g', 'S')) {
            if (asciiHead.contains("opushead") || ext.equals("opus")) {
                return DetectedFormat.OPUS;
            }
            return DetectedFormat.OGG;
        }
        if (header.length >= 12 && startsWith(header, 'R', 'I', 'F', 'F')
                && header[8] == 'W' && header[9] == 'A' && header[10] == 'V' && header[11] == 'E') {
            return DetectedFormat.WAV;
        }
        if (header.length >= 8 && header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p') {
            return ext.equals("m4a") ? DetectedFormat.M4A : DetectedFormat.M4B;
        }
        if (startsWith(header, 'I', 'D', '3')
                || (header.length >= 2 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xE0) == 0xE0)) {
            return DetectedFormat.MP3;
        }

        if (ext.equals("txt")) {
            return DetectedFormat.TXT;
        }
        if (AUDIO_EXTS.contains(ext)) {
            return switch (ext) {
                case "m4b" -> DetectedFormat.M4B;
                case "m4a" -> DetectedFormat.M4A;
                case "flac" -> DetectedFormat.FLAC;
                case "opus" -> DetectedFormat.OPUS;
                case "ogg", "oga" -> DetectedFormat.OGG;
                case "wav" -> DetectedFormat.WAV;
                default -> DetectedFormat.MP3;
            };
        }
        return DetectedFormat.UNKNOWN;
    }

    private static DetectedFormat classifyZip(Path file, String fileName, String ext) {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry mime = zip.getEntry("mimetype");
            if (mime != null) {
                try (InputStream in = zip.getInputStream(mime)) {
                    String content = new String(in.readNBytes(64), StandardCharsets.UTF_8).trim();
                    if ("application/epub+zip".equalsIgnoreCase(content)) {
                        return (fileName.endsWith(".kepub.epub") || ext.equals("kepub"))
                                ? DetectedFormat.KEPUB
                                : DetectedFormat.EPUB;
                    }
                }
            }
            if (zip.getEntry("META-INF/container.xml") != null) {
                return (fileName.endsWith(".kepub.epub") || ext.equals("kepub"))
                        ? DetectedFormat.KEPUB
                        : DetectedFormat.EPUB;
            }
            if (COMIC_EXTS.contains(ext) || zip.getEntry("ComicInfo.xml") != null) {
                return DetectedFormat.CBZ;
            }
            // Check if ZIP holds images (disguised CBZ with .cbr extension, etc.)
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                String n = entries.nextElement().getName().toLowerCase(Locale.ROOT);
                if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")) {
                    return DetectedFormat.CBZ;
                }
            }
        } catch (IOException ignored) {
            // Corrupt ZIP
        }
        return DetectedFormat.UNKNOWN;
    }

    private static boolean startsWith(byte[] buf, char... chars) {
        if (buf.length < chars.length) {
            return false;
        }
        for (int i = 0; i < chars.length; i++) {
            if (buf[i] != (byte) chars[i]) {
                return false;
            }
        }
        return true;
    }
}
