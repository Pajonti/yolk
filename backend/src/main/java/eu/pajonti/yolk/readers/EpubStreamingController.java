package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resource-by-resource streaming EPUB endpoint for Foliate.js (ADR-06 / REQ-09-01)
 * plus Byte-Range raw endpoint for MOBI/AZW3/FB2.
 */
@RestController
@RequestMapping("/api/v1/reader")
public class EpubStreamingController {

    private static final long MAX_ENTRY_BYTES = 32L * 1024 * 1024;
    private static final long CHUNK_SIZE = 2L * 1024 * 1024;

    public record EpubManifestItem(String id, String href, String mediaType, String properties) {}
    public record EpubInfoResponse(
            String fileId,
            String workId,
            String fileName,
            String fileType,
            String opfPath,
            String opfDir,
            boolean fixedLayout,
            String pageProgressionDirection,
            List<EpubManifestItem> manifest,
            List<String> spine,
            List<String> entries
    ) {}

    private final ReaderFileResolver fileResolver;

    public EpubStreamingController(ReaderFileResolver fileResolver) {
        this.fileResolver = fileResolver;
    }

    @GetMapping("/epub/{fileId}/info")
    public EpubInfoResponse getEpubInfo(@PathVariable String fileId) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        Path epubPath = resolved.diskPath();

        try (ZipFile zip = new ZipFile(epubPath.toFile())) {
            List<String> allEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            String fallbackOpf = null;
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (!ze.isDirectory()) {
                    allEntries.add(ze.getName());
                    if (fallbackOpf == null && ze.getName().toLowerCase(Locale.ROOT).endsWith(".opf")) {
                        fallbackOpf = ze.getName();
                    }
                }
            }

            String opfPath = resolveOpfPath(zip, fallbackOpf);
            String opfDir = "";
            if (opfPath != null && opfPath.contains("/")) {
                opfDir = opfPath.substring(0, opfPath.lastIndexOf('/') + 1);
            }

            List<EpubManifestItem> manifest = new ArrayList<>();
            List<String> spine = new ArrayList<>();
            boolean fixedLayout = resolved.file().getIsFixedLayout() == 1;
            String direction = "ltr";

            if (opfPath != null) {
                ZipEntry opfEntry = zip.getEntry(opfPath);
                if (opfEntry != null) {
                    try (InputStream in = zip.getInputStream(opfEntry)) {
                        Document doc = XmlSafeParser.parseBytes(in.readNBytes(2 * 1024 * 1024));
                        NodeList items = doc.getElementsByTagNameNS("*", "item");
                        for (int i = 0; i < items.getLength(); i++) {
                            if (items.item(i) instanceof Element el) {
                                manifest.add(new EpubManifestItem(
                                        el.getAttribute("id"),
                                        el.getAttribute("href"),
                                        el.getAttribute("media-type"),
                                        el.getAttribute("properties")
                                ));
                            }
                        }
                        NodeList spines = doc.getElementsByTagNameNS("*", "spine");
                        if (spines.getLength() > 0 && spines.item(0) instanceof Element sp) {
                            String dir = sp.getAttribute("page-progression-direction");
                            if (!dir.isBlank()) direction = dir;
                        }
                        NodeList itemrefs = doc.getElementsByTagNameNS("*", "itemref");
                        for (int i = 0; i < itemrefs.getLength(); i++) {
                            if (itemrefs.item(i) instanceof Element el) {
                                String idref = el.getAttribute("idref");
                                if (!idref.isBlank()) spine.add(idref);
                            }
                        }
                        NodeList metas = doc.getElementsByTagNameNS("*", "meta");
                        for (int i = 0; i < metas.getLength(); i++) {
                            if (metas.item(i) instanceof Element el) {
                                if ("rendition:layout".equalsIgnoreCase(el.getAttribute("property"))
                                        && "pre-paginated".equalsIgnoreCase(el.getTextContent().trim())) {
                                    fixedLayout = true;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                        // Best-effort OPF inspection
                    }
                }
            }

            return new EpubInfoResponse(
                    resolved.file().getId(),
                    resolved.work().getId(),
                    resolved.file().getFileName(),
                    resolved.file().getFileType(),
                    opfPath,
                    opfDir,
                    fixedLayout,
                    direction,
                    manifest,
                    spine,
                    allEntries
            );
        }
    }

    @GetMapping("/epub/{fileId}/file/{*entryPath}")
    public ResponseEntity<byte[]> streamEpubEntry(
            @PathVariable String fileId,
            @PathVariable String entryPath
    ) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        String cleanPath = sanitizeZipEntryPath(entryPath);

        try (ZipFile zip = new ZipFile(resolved.diskPath().toFile())) {
            ZipEntry entry = zip.getEntry(cleanPath);
            // Auto-synthesize minimal META-INF/container.xml for broken EPUBs
            if (entry == null && "META-INF/container.xml".equalsIgnoreCase(cleanPath)) {
                String fallbackOpf = findFirstOpf(zip);
                if (fallbackOpf != null) {
                    String xml = """
                            <?xml version="1.0" encoding="UTF-8"?>
                            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                              <rootfiles>
                                <rootfile full-path="%s" media-type="application/oebps-package+xml"/>
                              </rootfiles>
                            </container>
                            """.formatted(fallbackOpf);
                    return ResponseEntity.ok()
                            .contentType(MediaType.APPLICATION_XML)
                            .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                            .body(xml.getBytes());
                }
            }
            if (entry == null || entry.isDirectory()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "EPUB entry not found: " + cleanPath);
            }
            if (entry.getSize() > MAX_ENTRY_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "EPUB entry exceeds limit");
            }
            byte[] bytes;
            try (InputStream in = zip.getInputStream(entry)) {
                bytes = in.readNBytes((int) MAX_ENTRY_BYTES);
            }
            String etag = "\"" + resolved.file().getId() + "-" + entry.getCrc() + "-" + bytes.length + "\"";
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(guessMimeType(cleanPath)))
                    .eTag(etag)
                    .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                    .body(bytes);
        }
    }

    @GetMapping("/ebook/{fileId}/raw")
    public ResponseEntity<ResourceRegion> streamRawEbook(
            @PathVariable String fileId,
            @RequestHeader HttpHeaders headers
    ) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        return buildByteRangeResponse(resolved.diskPath(), resolved.file().getFileName(), headers, guessMimeType(resolved.file().getFileName()));
    }

    public static ResponseEntity<ResourceRegion> buildByteRangeResponse(
            Path diskPath,
            String fileName,
            HttpHeaders headers,
            String mimeType
    ) throws IOException {
        long length = Files.size(diskPath);
        long mtime = Files.getLastModifiedTime(diskPath).toMillis();
        String etag = "\"" + mtime + "-" + length + "\"";
        FileSystemResource resource = new FileSystemResource(diskPath);

        List<HttpRange> ranges = headers.getRange();
        ResourceRegion region;
        HttpStatus status;
        if (ranges.isEmpty()) {
            region = new ResourceRegion(resource, 0, length);
            status = HttpStatus.OK;
        } else {
            HttpRange range = ranges.getFirst();
            long start = range.getRangeStart(length);
            long end = range.getRangeEnd(length);
            long rangeLength = Math.min(CHUNK_SIZE, end - start + 1);
            region = new ResourceRegion(resource, start, rangeLength);
            status = HttpStatus.PARTIAL_CONTENT;
        }

        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType(mimeType))
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + fileName.replace("\"", "") + "\"")
                .eTag(etag)
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(15)).cachePrivate())
                .body(region);
    }

    static String sanitizeZipEntryPath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty entry path");
        }
        String normalized = raw.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.contains("\0") || normalized.equals("..")
                || normalized.startsWith("../") || normalized.contains("/../") || normalized.endsWith("/..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Path traversal rejected");
        }
        return normalized;
    }

    private String resolveOpfPath(ZipFile zip, String fallbackOpf) {
        ZipEntry container = zip.getEntry("META-INF/container.xml");
        if (container != null) {
            try (InputStream in = zip.getInputStream(container)) {
                Document doc = XmlSafeParser.parseBytes(in.readNBytes(256 * 1024));
                NodeList rootfiles = doc.getElementsByTagNameNS("*", "rootfile");
                for (int i = 0; i < rootfiles.getLength(); i++) {
                    if (rootfiles.item(i) instanceof Element el) {
                        String fp = el.getAttribute("full-path");
                        if (fp != null && !fp.isBlank() && zip.getEntry(fp) != null) {
                            return fp;
                        }
                    }
                }
            } catch (Exception ignored) {
                // Fall back to first *.opf
            }
        }
        return fallbackOpf;
    }

    private String findFirstOpf(ZipFile zip) {
        var en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry ze = en.nextElement();
            if (!ze.isDirectory() && ze.getName().toLowerCase(Locale.ROOT).endsWith(".opf")) {
                return ze.getName();
            }
        }
        return null;
    }

    static String guessMimeType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".xhtml") || lower.endsWith(".xht")) return "application/xhtml+xml";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".otf")) return "font/otf";
        if (lower.endsWith(".opf")) return "application/oebps-package+xml";
        if (lower.endsWith(".ncx")) return "application/x-dtbncx+xml";
        if (lower.endsWith(".xml") || lower.endsWith(".fb2")) return "application/xml";
        if (lower.endsWith(".epub")) return "application/epub+zip";
        if (lower.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }
}
