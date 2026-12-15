package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.extractors.CbxExtractor;
import eu.pajonti.yolk.jooq.tables.ComicMetadata;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.records.ComicMetadataRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * CBZ/CBR/CB7/CBT comic reader streaming API (REQ-09-03):
 * - Pre-loads exact page image dimensions via ImageIO header reader (zero full decode, zero CLS).
 * - Detects panoramic double-page spreads (width > height * 1.25).
 * - Streams CBZ directly from ZipFile and caches extracted CBR/CB7/CBT under /config/cache/cbx/{fileId}/.
 */
@RestController
@RequestMapping("/api/v1/reader/cbx")
public class CbxStreamingController {

    private static final Logger log = LoggerFactory.getLogger(CbxStreamingController.class);
    private static final int MAX_PAGE_BYTES = 40 * 1024 * 1024;

    public record ComicPageInfo(int index, String name, int width, int height, boolean panoramic, String mimeType) {}
    public record SeriesNeighbor(String workId, String fileId, String positionStr) {}
    public record ComicManifestResponse(
            String fileId,
            String workId,
            String title,
            int pageCount,
            boolean manga,
            String readingDirection,
            List<ComicPageInfo> pages,
            Map<String, Object> comicInfo,
            SeriesNeighbor prevVolume,
            SeriesNeighbor nextVolume
    ) {}

    private final ReaderFileResolver fileResolver;
    private final YolkProperties properties;
    private final DSLContext readDsl;

    public CbxStreamingController(
            ReaderFileResolver fileResolver,
            YolkProperties properties,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.fileResolver = fileResolver;
        this.properties = properties;
        this.readDsl = readDsl;
    }

    @GetMapping("/{fileId}/manifest")
    public ComicManifestResponse getManifest(@PathVariable String fileId) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        Path archivePath = resolved.diskPath();
        String fileType = resolved.file().getFileType();

        List<ComicPageInfo> pages = new ArrayList<>();
        if ("CBZ".equalsIgnoreCase(fileType) || archivePath.toString().toLowerCase(Locale.ROOT).endsWith(".cbz")) {
            try (ZipFile zip = new ZipFile(archivePath.toFile())) {
                List<String> imageNames = listSortedZipImages(zip);
                for (int i = 0; i < imageNames.size(); i++) {
                    String name = imageNames.get(i);
                    ZipEntry ze = zip.getEntry(name);
                    int[] dims = ze == null ? new int[]{0, 0} : sniffZipImageDimensions(zip, ze);
                    boolean panoramic = dims[0] > 0 && dims[1] > 0 && dims[0] > dims[1] * 1.25;
                    pages.add(new ComicPageInfo(i, name, dims[0], dims[1], panoramic, EpubStreamingController.guessMimeType(name)));
                }
            }
        } else {
            Path cacheDir = ensureCliExtracted(fileId, archivePath);
            List<Path> files = listSortedDiskImages(cacheDir);
            for (int i = 0; i < files.size(); i++) {
                Path p = files.get(i);
                String rel = cacheDir.relativize(p).toString().replace('\\', '/');
                int[] dims = sniffPathImageDimensions(p);
                boolean panoramic = dims[0] > 0 && dims[1] > 0 && dims[0] > dims[1] * 1.25;
                pages.add(new ComicPageInfo(i, rel, dims[0], dims[1], panoramic, EpubStreamingController.guessMimeType(rel)));
            }
        }

        ComicMetadataRecord cm = readDsl.selectFrom(ComicMetadata.COMIC_METADATA)
                .where(ComicMetadata.COMIC_METADATA.WORK_ID.eq(resolved.work().getId()))
                .fetchOne();
        Map<String, Object> infoMap = new LinkedHashMap<>();
        boolean manga = false;
        String direction = "LTR";
        if (cm != null) {
            manga = cm.getIsManga() == 1;
            direction = cm.getReadingDirection() != null ? cm.getReadingDirection() : (manga ? "RTL" : "LTR");
            if (cm.getIssueNumber() != null) infoMap.put("issueNumber", cm.getIssueNumber());
            if (cm.getVolumeName() != null) infoMap.put("volumeName", cm.getVolumeName());
            if (cm.getVolumeNumber() != null) infoMap.put("volumeNumber", cm.getVolumeNumber());
            if (cm.getStoryArc() != null) infoMap.put("storyArc", cm.getStoryArc());
            if (cm.getImprint() != null) infoMap.put("imprint", cm.getImprint());
            if (cm.getComicFormat() != null) infoMap.put("comicFormat", cm.getComicFormat());
            infoMap.put("blackAndWhite", cm.getBlackAndWhite() == 1);
            infoMap.put("manga", manga);
            infoMap.put("readingDirection", direction);
            if (cm.getWebLink() != null) infoMap.put("webLink", cm.getWebLink());
            if (cm.getNotes() != null) infoMap.put("notes", cm.getNotes());
        }

        SeriesNeighbor[] neighbors = resolveSeriesNeighbors(resolved.work().getId());
        return new ComicManifestResponse(
                resolved.file().getId(),
                resolved.work().getId(),
                resolved.work().getTitle(),
                pages.size(),
                manga,
                direction,
                pages,
                infoMap,
                neighbors[0],
                neighbors[1]
        );
    }

    @GetMapping("/{fileId}/page/{index}")
    public ResponseEntity<byte[]> getPage(@PathVariable String fileId, @PathVariable int index) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        if (index < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid page index");
        }
        var resolved = fileResolver.resolveForRead(principal, fileId);
        Path archivePath = resolved.diskPath();
        String fileType = resolved.file().getFileType();

        byte[] bytes;
        String mime;
        String etag;

        if ("CBZ".equalsIgnoreCase(fileType) || archivePath.toString().toLowerCase(Locale.ROOT).endsWith(".cbz")) {
            try (ZipFile zip = new ZipFile(archivePath.toFile())) {
                List<String> imageNames = listSortedZipImages(zip);
                if (index >= imageNames.size()) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Page index out of bounds");
                }
                String name = imageNames.get(index);
                ZipEntry ze = zip.getEntry(name);
                if (ze == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Page missing");
                try (InputStream in = zip.getInputStream(ze)) {
                    bytes = in.readNBytes(MAX_PAGE_BYTES);
                }
                mime = EpubStreamingController.guessMimeType(name);
                etag = "\"" + fileId + "-p" + index + "-" + ze.getCrc() + "\"";
            }
        } else {
            Path cacheDir = ensureCliExtracted(fileId, archivePath);
            List<Path> files = listSortedDiskImages(cacheDir);
            if (index >= files.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Page index out of bounds");
            }
            Path pageFile = files.get(index);
            bytes = Files.readAllBytes(pageFile);
            mime = EpubStreamingController.guessMimeType(pageFile.getFileName().toString());
            etag = "\"" + fileId + "-p" + index + "-" + bytes.length + "\"";
        }

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mime))
                .eTag(etag)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(24)).cachePrivate())
                .body(bytes);
    }

    private List<String> listSortedZipImages(ZipFile zip) {
        List<String> names = new ArrayList<>();
        var en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            if (!e.isDirectory() && CbxExtractor.isComicImageEntry(e.getName())) {
                names.add(e.getName());
            }
        }
        names.sort(CbxExtractor.NATURAL_ORDER);
        return names;
    }

    private Path ensureCliExtracted(String fileId, Path archivePath) throws IOException {
        Path cacheDir = properties.configPath().resolve("cache").resolve("cbx").resolve(fileId);
        Path marker = cacheDir.resolve(".yolk-ready");
        if (Files.exists(marker)) {
            return cacheDir;
        }
        Files.createDirectories(cacheDir);
        try {
            Process p = new ProcessBuilder("bsdtar", "-xf", archivePath.toAbsolutePath().toString(), "-C", cacheDir.toString())
                    .redirectErrorStream(true).start();
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                Process p7 = new ProcessBuilder("7zz", "x", "-y", "-o" + cacheDir, archivePath.toAbsolutePath().toString())
                        .redirectErrorStream(true).start();
                if (!p7.waitFor(30, TimeUnit.SECONDS) || p7.exitValue() != 0) {
                    p7.destroyForcibly();
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Unable to extract comic archive");
                }
            }
            Files.writeString(marker, String.valueOf(Files.getLastModifiedTime(archivePath).toMillis()));
            return cacheDir;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted extracting comic archive", e);
        }
    }

    private List<Path> listSortedDiskImages(Path dir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (CbxExtractor.isComicImageEntry(rel)) {
                    out.add(p);
                }
            }
        }
        out.sort(Comparator.comparing(f -> dir.relativize(f).toString().replace('\\', '/'), CbxExtractor.NATURAL_ORDER));
        return out;
    }

    private int[] sniffZipImageDimensions(ZipFile zip, ZipEntry ze) {
        try (InputStream in = zip.getInputStream(ze);
             ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(in.readNBytes(256 * 1024)))) {
            return readDimensions(iis);
        } catch (Exception e) {
            log.trace("Image header sniff skipped for {}: {}", ze.getName(), e.getMessage());
            return new int[]{0, 0};
        }
    }

    private int[] sniffPathImageDimensions(Path path) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(path.toFile())) {
            return readDimensions(iis);
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    private int[] readDimensions(ImageInputStream iis) throws IOException {
        if (iis == null) return new int[]{0, 0};
        Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
        if (!readers.hasNext()) return new int[]{0, 0};
        ImageReader reader = readers.next();
        try {
            reader.setInput(iis, true, true);
            return new int[]{reader.getWidth(0), reader.getHeight(0)};
        } finally {
            reader.dispose();
        }
    }

    private SeriesNeighbor[] resolveSeriesNeighbors(String workId) {
        var current = readDsl.selectFrom(WorkSeries.WORK_SERIES)
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .limit(1)
                .fetchOne();
        if (current == null) return new SeriesNeighbor[]{null, null};

        var ordered = readDsl.select(WorkSeries.WORK_SERIES.WORK_ID, WorkSeries.WORK_SERIES.POSITION_STR)
                .from(WorkSeries.WORK_SERIES)
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(current.getSeriesId()))
                .orderBy(WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast(), WorkSeries.WORK_SERIES.WORK_ID.asc())
                .fetch();

        int idx = -1;
        for (int i = 0; i < ordered.size(); i++) {
            if (workId.equals(ordered.get(i).value1())) {
                idx = i;
                break;
            }
        }
        SeriesNeighbor prev = idx > 0 ? toNeighbor(ordered.get(idx - 1).value1(), ordered.get(idx - 1).value2()) : null;
        SeriesNeighbor next = (idx >= 0 && idx + 1 < ordered.size()) ? toNeighbor(ordered.get(idx + 1).value1(), ordered.get(idx + 1).value2()) : null;
        return new SeriesNeighbor[]{prev, next};
    }

    private SeriesNeighbor toNeighbor(String workId, String pos) {
        String fileId = readDsl.select(MediaFiles.MEDIA_FILES.ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc())
                .limit(1)
                .fetchOne(0, String.class);
        return new SeriesNeighbor(workId, fileId, pos);
    }
}
