package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.security.SsrfGuard;
import net.coobird.thumbnailator.Thumbnails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Dual-cover & series-mosaic storage service (REQ-03-06):
 * - Supports book & audio covers independently per work.
 * - Reads JPEG/PNG/GIF/WebP (via TwelveMonkeys WebP ImageIO plugin).
 * - Generates cached multi-resolution JPEG thumbnails (OG, LG, MD, SM) under /config/covers.
 * - Generates 2x2 Series Mosaic covers.
 * - Downloads remote covers strictly through SsrfGuard.Policy.STRICT with 10 MiB cap.
 */
@Service
public class CoverStorageService {

    private static final Logger log = LoggerFactory.getLogger(CoverStorageService.class);
    private static final int MAX_REMOTE_BYTES = 10 * 1024 * 1024;

    public enum CoverSlot {
        BOOK("book"),
        AUDIO("audio");

        private final String prefix;

        CoverSlot(String prefix) {
            this.prefix = prefix;
        }

        public String prefix() {
            return prefix;
        }
    }

    public enum CoverSize {
        OG(1600),
        LG(600),
        MD(360),
        SM(180);

        private final int maxWidth;

        CoverSize(int maxWidth) {
            this.maxWidth = maxWidth;
        }

        public int maxWidth() {
            return maxWidth;
        }
    }

    public record StoredCover(String relativePath, String hash) {}

    private final YolkProperties properties;
    private final SsrfGuard ssrfGuard;
    private final RestClient restClient;

    public CoverStorageService(YolkProperties properties, SsrfGuard ssrfGuard) {
        this.properties = properties;
        this.ssrfGuard = ssrfGuard;
        this.restClient = RestClient.builder().build();
    }

    public Path coversRoot() {
        return properties.configPath().resolve("covers").toAbsolutePath().normalize();
    }

    public StoredCover storeCoverBytes(String workId, CoverSlot slot, byte[] rawBytes) throws IOException {
        return storeCoverBytes(workId, slot, rawBytes, false);
    }

    public StoredCover storeCoverBytes(String workId, CoverSlot slot, byte[] rawBytes, boolean applySmartCrop) throws IOException {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IllegalArgumentException("Cover image data is empty");
        }
        BufferedImage source = decodeImage(rawBytes);
        if (source == null) {
            throw new IllegalArgumentException("Unsupported or corrupted cover image");
        }

        Path workDir = coversRoot().resolve(sanitizeId(workId));
        Files.createDirectories(workDir);

        BufferedImage rgb = toRgb(source);
        if (applySmartCrop) {
            rgb = smartCrop(rgb);
        }
        byte[] ogBytes = encodeJpeg(rgb, CoverSize.OG.maxWidth(), 0.90f);
        String hash = KoReaderPartialMd5.computeSha256(ogBytes).substring(0, 16);

        writeVariant(workDir.resolve(slot.prefix() + "_og.jpg"), ogBytes);
        writeVariant(workDir.resolve(slot.prefix() + "_lg.jpg"), encodeJpeg(rgb, CoverSize.LG.maxWidth(), 0.86f));
        writeVariant(workDir.resolve(slot.prefix() + "_md.jpg"), encodeJpeg(rgb, CoverSize.MD.maxWidth(), 0.84f));
        writeVariant(workDir.resolve(slot.prefix() + "_sm.jpg"), encodeJpeg(rgb, CoverSize.SM.maxWidth(), 0.80f));

        String relPath = sanitizeId(workId) + "/" + slot.prefix() + "_og.jpg";
        return new StoredCover(relPath, hash);
    }

    /**
     * Smart Cover Cropping (REQ-03-06): trims solid/near-uniform letterbox bands (webtoon/scan borders)
     * while clamping safely so at least 55% of original dimensions are preserved.
     */
    public BufferedImage smartCrop(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        if (w < 40 || h < 40) return img;

        int tol = 18;
        int topColor = img.getRGB(0, 0);
        int botColor = img.getRGB(0, h - 1);
        int leftColor = img.getRGB(0, h / 2);
        int rightColor = img.getRGB(w - 1, h / 2);

        int maxTrimY = (int) (h * 0.22);
        int maxTrimX = (int) (w * 0.22);

        int top = 0;
        while (top < maxTrimY && isRowUniform(img, top, w, topColor, tol)) top++;

        int bottom = h - 1;
        while (bottom > h - 1 - maxTrimY && isRowUniform(img, bottom, w, botColor, tol)) bottom--;

        int left = 0;
        while (left < maxTrimX && isColUniform(img, left, top, bottom, leftColor, tol)) left++;

        int right = w - 1;
        while (right > w - 1 - maxTrimX && isColUniform(img, right, top, bottom, rightColor, tol)) right--;

        int newW = right - left + 1;
        int newH = bottom - top + 1;
        if (newW < (int) (w * 0.55) || newH < (int) (h * 0.55) || (top == 0 && bottom == h - 1 && left == 0 && right == w - 1)) {
            return img;
        }
        BufferedImage sub = img.getSubimage(left, top, newW, newH);
        BufferedImage copy = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        g.drawImage(sub, 0, 0, null);
        g.dispose();
        return copy;
    }

    public StoredCover smartCropExistingCover(String workId, CoverSlot slot) throws IOException {
        Path existing = resolveCoverVariant(workId, slot, CoverSize.OG)
                .orElseThrow(() -> new IllegalArgumentException("No cover found to crop for work " + workId));
        return storeCoverBytes(workId, slot, Files.readAllBytes(existing), true);
    }

    /**
     * Procedural HD Cover Generator (600x900 book / 600x600 audio, REQ-03-06):
     * Renders editorial-grade typographic covers with deterministic or user-selected literary palettes.
     */
    public StoredCover generateProceduralCover(
            String workId,
            CoverSlot slot,
            String title,
            String author,
            String series,
            String style
    ) throws IOException {
        int w = 600;
        int h = slot == CoverSlot.AUDIO ? 600 : 900;

        Color[][] palettes = {
                {new Color(14, 58, 52), new Color(24, 98, 84), new Color(236, 200, 122), new Color(246, 245, 240)},     // emerald
                {new Color(28, 25, 23), new Color(58, 49, 44), new Color(217, 152, 82), new Color(250, 246, 238)},     // editorial
                {new Color(15, 23, 42), new Color(30, 41, 82), new Color(147, 197, 253), new Color(248, 250, 252)},    // midnight
                {new Color(102, 41, 29), new Color(154, 62, 42), new Color(247, 214, 160), new Color(253, 248, 242)},  // terracotta
                {new Color(23, 37, 84), new Color(37, 74, 156), new Color(191, 219, 254), new Color(248, 250, 252)}    // cobalt
        };
        int idx = switch (style == null ? "" : style.trim().toLowerCase(Locale.ROOT)) {
            case "emerald" -> 0;
            case "editorial" -> 1;
            case "midnight" -> 2;
            case "terracotta" -> 3;
            case "cobalt" -> 4;
            default -> Math.abs((workId + ":" + title).hashCode()) % palettes.length;
        };
        Color bgTop = palettes[idx][0];
        Color bgBot = palettes[idx][1];
        Color accent = palettes[idx][2];
        Color ink = palettes[idx][3];

        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setPaint(new GradientPaint(0, 0, bgTop, w, h, bgBot));
        g.fillRect(0, 0, w, h);

        // Ornamental geometric frame & spine rule
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 45));
        g.fillRect(0, 0, 28, h);
        g.setStroke(new BasicStroke(2f));
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 140));
        g.drawRect(44, 44, w - 88, h - 88);
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 38));
        g.drawOval(w - 260, h - 260, 320, 320);
        g.drawOval(w - 220, h - 220, 240, 240);

        // Series badge at top
        int cursorY = 120;
        if (series != null && !series.isBlank()) {
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 19));
            g.setColor(accent);
            g.drawString(series.toUpperCase(Locale.ROOT), 76, cursorY);
            cursorY += 26;
            g.fillRect(76, cursorY, 72, 3);
            cursorY += 56;
        } else {
            g.setColor(accent);
            g.fillRect(76, cursorY - 12, 64, 3);
            cursorY += 42;
        }

        // Wrapped Title
        String safeTitle = (title == null || title.isBlank()) ? "Untitled" : title.trim();
        int fontSize = safeTitle.length() > 42 ? 36 : (safeTitle.length() > 24 ? 44 : 52);
        g.setFont(new Font(Font.SERIF, Font.BOLD, fontSize));
        g.setColor(ink);
        FontMetrics fm = g.getFontMetrics();
        List<String> lines = wrapText(safeTitle, fm, w - 152, 5);
        for (String line : lines) {
            g.drawString(line, 76, cursorY);
            cursorY += fm.getHeight() + 4;
        }

        // Author footer
        String safeAuthor = (author == null || author.isBlank()) ? "Yolk Library" : author.trim();
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 24));
        g.setColor(new Color(ink.getRed(), ink.getGreen(), ink.getBlue(), 220));
        g.drawString(safeAuthor, 76, h - 96);

        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        g.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 180));
        g.drawString("YOLK EDITION", 76, h - 64);

        g.dispose();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", baos);
        return storeCoverBytes(workId, slot, baos.toByteArray(), false);
    }

    private boolean isRowUniform(BufferedImage img, int y, int w, int refRgb, int tol) {
        int step = Math.max(1, w / 64);
        for (int x = 0; x < w; x += step) {
            if (!colorWithin(img.getRGB(x, y), refRgb, tol)) return false;
        }
        return true;
    }

    private boolean isColUniform(BufferedImage img, int x, int top, int bottom, int refRgb, int tol) {
        int step = Math.max(1, (bottom - top + 1) / 64);
        for (int y = top; y <= bottom; y += step) {
            if (!colorWithin(img.getRGB(x, y), refRgb, tol)) return false;
        }
        return true;
    }

    private boolean colorWithin(int rgb1, int rgb2, int tol) {
        int r = Math.abs(((rgb1 >> 16) & 0xFF) - ((rgb2 >> 16) & 0xFF));
        int g = Math.abs(((rgb1 >> 8) & 0xFF) - ((rgb2 >> 8) & 0xFF));
        int b = Math.abs((rgb1 & 0xFF) - (rgb2 & 0xFF));
        return r <= tol && g <= tol && b <= tol;
    }

    private List<String> wrapText(String text, FontMetrics fm, int maxWidth, int maxLines) {
        List<String> lines = new ArrayList<>();
        String[] words = text.split("\\s+");
        StringBuilder current = new StringBuilder();
        for (String w : words) {
            String candidate = current.isEmpty() ? w : current + " " + w;
            if (fm.stringWidth(candidate) <= maxWidth) {
                current = new StringBuilder(candidate);
            } else {
                if (!current.isEmpty()) {
                    lines.add(current.toString());
                    if (lines.size() >= maxLines) return lines;
                }
                current = new StringBuilder(w);
            }
        }
        if (!current.isEmpty() && lines.size() < maxLines) {
            lines.add(current.toString());
        }
        return lines;
    }

    public StoredCover downloadAndStoreCover(String workId, CoverSlot slot, String url) throws IOException {
        URI uri = URI.create(url.trim());
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
        byte[] bytes = restClient.get()
                .uri(uri)
                .header("User-Agent", "Yolk/" + properties.version())
                .retrieve()
                .body(byte[].class);
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_REMOTE_BYTES) {
            throw new IOException("Remote cover response empty or exceeds 10 MiB limit");
        }
        return storeCoverBytes(workId, slot, bytes);
    }

    public Optional<Path> resolveCoverVariant(String workId, CoverSlot slot, CoverSize size) {
        Path candidate = coversRoot()
                .resolve(sanitizeId(workId))
                .resolve(slot.prefix() + "_" + size.name().toLowerCase() + ".jpg")
                .normalize();
        if (!candidate.startsWith(coversRoot()) || !Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    public Optional<Path> buildOrGetSeriesMosaic(String seriesId, List<String> workIds) {
        if (workIds == null || workIds.isEmpty()) {
            return Optional.empty();
        }
        List<Path> inputs = workIds.stream()
                .map(id -> resolveCoverVariant(id, CoverSlot.BOOK, CoverSize.MD)
                        .or(() -> resolveCoverVariant(id, CoverSlot.AUDIO, CoverSize.MD)))
                .flatMap(Optional::stream)
                .limit(4)
                .toList();
        if (inputs.isEmpty()) {
            return Optional.empty();
        }

        try {
            Path seriesDir = coversRoot().resolve("series");
            Files.createDirectories(seriesDir);
            Path out = seriesDir.resolve(sanitizeId(seriesId) + "_mosaic.jpg");

            int w = 600;
            int h = 900;
            BufferedImage canvas = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = canvas.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setColor(new Color(26, 27, 32));
            g.fillRect(0, 0, w, h);

            if (inputs.size() == 1) {
                BufferedImage img = ImageIO.read(inputs.getFirst().toFile());
                if (img != null) {
                    g.drawImage(img, 0, 0, w, h, null);
                }
            } else {
                int halfW = w / 2;
                int halfH = h / 2;
                int[][] coords = {{0, 0}, {halfW, 0}, {0, halfH}, {halfW, halfH}};
                for (int i = 0; i < 4; i++) {
                    Path src = inputs.get(i % inputs.size());
                    BufferedImage img = ImageIO.read(src.toFile());
                    if (img != null) {
                        g.drawImage(img, coords[i][0], coords[i][1], halfW, halfH, null);
                    }
                }
            }
            g.dispose();

            byte[] jpeg = encodeJpeg(canvas, w, 0.85f);
            writeVariant(out, jpeg);
            return Optional.of(out);
        } catch (IOException e) {
            log.warn("Failed to build series mosaic for {}: {}", seriesId, e.getMessage());
            return Optional.empty();
        }
    }

    public void deleteWorkCovers(String workId) {
        Path workDir = coversRoot().resolve(sanitizeId(workId)).normalize();
        if (!workDir.startsWith(coversRoot()) || !Files.exists(workDir)) {
            return;
        }
        try (var stream = Files.list(workDir)) {
            for (Path p : stream.toList()) {
                Files.deleteIfExists(p);
            }
            Files.deleteIfExists(workDir);
        } catch (IOException e) {
            log.debug("Could not delete cover dir {}: {}", workDir, e.getMessage());
        }
    }

    private BufferedImage decodeImage(byte[] bytes) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    private BufferedImage toRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }
        BufferedImage copy = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, src.getWidth(), src.getHeight());
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return copy;
    }

    private byte[] encodeJpeg(BufferedImage img, int maxWidth, float quality) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (img.getWidth() > maxWidth) {
            Thumbnails.of(img)
                    .width(maxWidth)
                    .keepAspectRatio(true)
                    .outputFormat("jpg")
                    .outputQuality(quality)
                    .toOutputStream(out);
        } else {
            Thumbnails.of(img)
                    .scale(1.0)
                    .outputFormat("jpg")
                    .outputQuality(quality)
                    .toOutputStream(out);
        }
        return out.toByteArray();
    }

    private void writeVariant(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private String sanitizeId(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
