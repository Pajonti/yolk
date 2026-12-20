package eu.pajonti.yolk.protocols.komga;

import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Komga REST API v1 endpoints (/komga/api/v1/**) for Mihon, Panels, Paperback, Kotatsu & Komelia.
 */
@RestController
@RequestMapping("/komga/api/v1")
public class KomgaController {

    private final KomgaService komgaService;
    private final CoverStorageService coverStorageService;
    private final ReaderFileResolver fileResolver;

    public KomgaController(
            KomgaService komgaService,
            CoverStorageService coverStorageService,
            ReaderFileResolver fileResolver
    ) {
        this.komgaService = komgaService;
        this.coverStorageService = coverStorageService;
        this.fileResolver = fileResolver;
    }

    @GetMapping("/libraries")
    public List<Map<String, Object>> libraries(@AuthenticationPrincipal YolkPrincipal principal) {
        return komgaService.listLibraries(principal);
    }

    @GetMapping("/series")
    public Map<String, Object> series(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(name = "library_id", required = false) String libraryId,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean clean,
            @RequestHeader(value = "X-Yolk-Komga-Clean", required = false) String cleanHeader
    ) {
        return komgaService.listSeries(principal, libraryId, search, page, size, clean || "true".equalsIgnoreCase(cleanHeader));
    }

    @GetMapping("/series/{seriesId}")
    public Map<String, Object> seriesById(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String seriesId,
            @RequestParam(defaultValue = "false") boolean clean,
            @RequestHeader(value = "X-Yolk-Komga-Clean", required = false) String cleanHeader
    ) {
        return komgaService.getSeries(principal, seriesId, clean || "true".equalsIgnoreCase(cleanHeader));
    }

    @GetMapping("/series/{seriesId}/books")
    public Map<String, Object> seriesBooks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String seriesId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean clean,
            @RequestHeader(value = "X-Yolk-Komga-Clean", required = false) String cleanHeader
    ) {
        return komgaService.listSeriesBooks(principal, seriesId, page, size, clean || "true".equalsIgnoreCase(cleanHeader));
    }

    @GetMapping("/books")
    public Map<String, Object> books(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(name = "library_id", required = false) String libraryId,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean clean,
            @RequestHeader(value = "X-Yolk-Komga-Clean", required = false) String cleanHeader
    ) {
        return komgaService.listBooks(principal, libraryId, search, page, size, clean || "true".equalsIgnoreCase(cleanHeader));
    }

    @GetMapping("/books/{bookId}")
    public Map<String, Object> bookById(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId,
            @RequestParam(defaultValue = "false") boolean clean,
            @RequestHeader(value = "X-Yolk-Komga-Clean", required = false) String cleanHeader
    ) {
        return komgaService.getBook(principal, bookId, clean || "true".equalsIgnoreCase(cleanHeader));
    }

    @GetMapping("/books/{bookId}/pages")
    public List<Map<String, Object>> bookPages(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId
    ) throws IOException {
        return komgaService.listBookPages(principal, bookId);
    }

    @GetMapping("/books/{bookId}/pages/{pageNumber}")
    public ResponseEntity<byte[]> bookPage(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId,
            @PathVariable int pageNumber,
            @RequestParam(required = false) String convert
    ) throws IOException {
        KomgaService.RenderedPage pg = komgaService.getBookPage(principal, bookId, pageNumber, convert);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(pg.mediaType()))
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofHours(24)))
                .body(pg.bytes());
    }

    @GetMapping("/books/{bookId}/thumbnail")
    public ResponseEntity<?> bookThumbnail(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId
    ) throws IOException {
        fileResolver.assertWorkVisible(principal, bookId);
        Optional<Path> cover = coverStorageService.resolveCoverVariant(bookId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.MD);
        if (cover.isPresent()) {
            return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(new FileSystemResource(cover.get()));
        }
        try {
            KomgaService.RenderedPage p1 = komgaService.getBookPage(principal, bookId, 1, "jpeg");
            return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(p1.bytes());
        } catch (Exception e) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/books/{bookId}/file")
    public ResponseEntity<Resource> bookFile(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId
    ) {
        Path path = komgaService.resolveBookFile(principal, bookId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(path.getFileName().toString()).build().toString())
                .body(new FileSystemResource(path));
    }

    @PatchMapping("/books/{bookId}/read-progress")
    public ResponseEntity<Void> patchReadProgress(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId,
            @RequestBody Map<String, Object> body
    ) {
        Integer page = body.get("page") instanceof Number n ? n.intValue() : null;
        Boolean completed = body.get("completed") instanceof Boolean b ? b : null;
        komgaService.updateReadProgress(principal, bookId, page, completed);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/books/{bookId}/read-progress")
    public ResponseEntity<Void> deleteReadProgress(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String bookId
    ) {
        komgaService.deleteReadProgress(principal, bookId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/collections")
    public Map<String, Object> collections(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return komgaService.listCollections(principal, page, size);
    }
}
