package eu.pajonti.yolk.protocols.sharing;

import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Open Podcasting 2.0 RSS Feeds management (/api/v1/rss) and public delivery (/feed/{slug}).
 */
@RestController
public class OpenRssController {

    private final OpenRssService rssService;
    private final CoverStorageService coverStorageService;

    public OpenRssController(OpenRssService rssService, CoverStorageService coverStorageService) {
        this.rssService = rssService;
        this.coverStorageService = coverStorageService;
    }

    @GetMapping("/api/v1/rss")
    public List<OpenRssService.RssFeedView> list(@AuthenticationPrincipal YolkPrincipal principal) {
        return rssService.listFeeds(principal);
    }

    @PostMapping("/api/v1/rss")
    @ResponseStatus(HttpStatus.CREATED)
    public OpenRssService.RssFeedView create(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody OpenRssService.CreateRssFeedRequest req
    ) {
        return rssService.createFeed(principal, req);
    }

    @DeleteMapping("/api/v1/rss/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal YolkPrincipal principal, @PathVariable String id) {
        rssService.deleteFeed(principal, id);
    }

    @GetMapping(value = "/feed/{slug}", produces = "application/rss+xml;charset=utf-8")
    public ResponseEntity<String> publicFeed(@PathVariable String slug, HttpServletRequest req) {
        String baseUrl = ServletUriComponentsBuilder.fromRequestUri(req).replacePath("").replaceQuery(null).build().toUriString();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/rss+xml;charset=utf-8")
                .body(rssService.renderRssXml(slug, baseUrl));
    }

    @GetMapping("/feed/{slug}/media/{mediaId}")
    public ResponseEntity<Resource> publicMedia(@PathVariable String slug, @PathVariable String mediaId) {
        var item = rssService.resolvePublicMedia(slug, mediaId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(item.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(item.diskPath().getFileName().toString()).build().toString())
                .body(new FileSystemResource(item.diskPath()));
    }

    @GetMapping("/feed/{slug}/cover")
    public ResponseEntity<Resource> publicCover(@PathVariable String slug) {
        Optional<String> workId = rssService.resolveCoverWorkId(slug);
        if (workId.isEmpty()) return ResponseEntity.notFound().build();
        Optional<Path> cover = coverStorageService.resolveCoverVariant(workId.get(), CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.LG)
                .or(() -> coverStorageService.resolveCoverVariant(workId.get(), CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.LG));
        if (cover.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(new FileSystemResource(cover.get()));
    }
}
