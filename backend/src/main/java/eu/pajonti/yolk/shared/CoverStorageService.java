package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.security.SsrfGuard;
import net.coobird.thumbnailator.Thumbnails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
        byte[] ogBytes = encodeJpeg(rgb, CoverSize.OG.maxWidth(), 0.90f);
        String hash = KoReaderPartialMd5.computeSha256(ogBytes).substring(0, 16);

        writeVariant(workDir.resolve(slot.prefix() + "_og.jpg"), ogBytes);
        writeVariant(workDir.resolve(slot.prefix() + "_lg.jpg"), encodeJpeg(rgb, CoverSize.LG.maxWidth(), 0.86f));
        writeVariant(workDir.resolve(slot.prefix() + "_md.jpg"), encodeJpeg(rgb, CoverSize.MD.maxWidth(), 0.84f));
        writeVariant(workDir.resolve(slot.prefix() + "_sm.jpg"), encodeJpeg(rgb, CoverSize.SM.maxWidth(), 0.80f));

        String relPath = sanitizeId(workId) + "/" + slot.prefix() + "_og.jpg";
        return new StoredCover(relPath, hash);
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
