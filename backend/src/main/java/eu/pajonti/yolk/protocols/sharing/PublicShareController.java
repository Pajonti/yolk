package eu.pajonti.yolk.protocols.sharing;

import eu.pajonti.yolk.jooq.tables.records.PublicSharesRecord;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Public Shares management (/api/v1/shares) and public endpoints (/share/{slug}).
 */
@RestController
public class PublicShareController {

    private final PublicShareService shareService;
    private final CoverStorageService coverStorageService;

    public PublicShareController(PublicShareService shareService, CoverStorageService coverStorageService) {
        this.shareService = shareService;
        this.coverStorageService = coverStorageService;
    }

    @GetMapping("/api/v1/shares")
    public List<PublicShareService.PublicShareView> list(@AuthenticationPrincipal YolkPrincipal principal) {
        return shareService.listShares(principal);
    }

    @PostMapping("/api/v1/shares")
    @ResponseStatus(HttpStatus.CREATED)
    public PublicShareService.PublicShareView create(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody PublicShareService.CreatePublicShareRequest req
    ) {
        return shareService.createShare(principal, req);
    }

    @DeleteMapping("/api/v1/shares/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal YolkPrincipal principal, @PathVariable String id) {
        shareService.deleteShare(principal, id);
    }

    @GetMapping(value = "/share/{slug}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> publicPage(
            @PathVariable String slug,
            @RequestParam(name = "t", required = false) Integer startSeconds,
            HttpServletRequest req
    ) {
        PublicSharesRecord share = shareService.requireActiveShare(slug);
        String cookie = SessionService.extractCookie(req, shareService.unlockCookieName(slug));
        if (!shareService.isUnlocked(share, cookie)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.TEXT_HTML)
                    .body(shareService.renderPasswordGateHtml(share, null));
        }
        shareService.incrementViewCount(share.getId());
        var media = shareService.resolveMedia(share);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(shareService.renderSharePageHtml(media, startSeconds));
    }

    @PostMapping(value = "/share/{slug}/unlock", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> unlockForm(
            @PathVariable String slug,
            @RequestParam String password,
            HttpServletRequest req,
            HttpServletResponse resp
    ) {
        try {
            String token = shareService.verifyPasswordAndIssueCookie(slug, password);
            attachUnlockCookie(slug, token, req, resp);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.LOCATION, "/share/" + slug)
                    .build();
        } catch (ResponseStatusException e) {
            PublicSharesRecord share = shareService.requireActiveShare(slug);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.TEXT_HTML)
                    .body(shareService.renderPasswordGateHtml(share, "Invalid password"));
        }
    }

    @PostMapping(value = "/share/{slug}/unlock", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> unlockJson(
            @PathVariable String slug,
            @RequestBody Map<String, String> body,
            HttpServletRequest req,
            HttpServletResponse resp
    ) {
        String token = shareService.verifyPasswordAndIssueCookie(slug, body != null ? body.get("password") : null);
        attachUnlockCookie(slug, token, req, resp);
        return ResponseEntity.ok(Map.of("unlocked", true, "slug", slug));
    }

    @GetMapping("/share/{slug}/stream")
    public ResponseEntity<Resource> stream(@PathVariable String slug, HttpServletRequest req) {
        PublicSharesRecord share = requireUnlockedShare(slug, req);
        var media = shareService.resolveMedia(share);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(media.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(media.fileName()).build().toString())
                .body(new FileSystemResource(media.diskPath()));
    }

    @GetMapping("/share/{slug}/download")
    public ResponseEntity<Resource> download(@PathVariable String slug, HttpServletRequest req) {
        PublicSharesRecord share = requireUnlockedShare(slug, req);
        if (share.getIsDownloadable() != 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Download is disabled for this share link");
        }
        var media = shareService.resolveMedia(share);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(media.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(media.fileName()).build().toString())
                .body(new FileSystemResource(media.diskPath()));
    }

    @GetMapping("/share/{slug}/cover")
    public ResponseEntity<Resource> cover(@PathVariable String slug, HttpServletRequest req) {
        PublicSharesRecord share = requireUnlockedShare(slug, req);
        var media = shareService.resolveMedia(share);
        if (media.coverWorkId() == null) return ResponseEntity.notFound().build();
        Optional<Path> p = coverStorageService.resolveCoverVariant(media.coverWorkId(), CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.LG)
                .or(() -> coverStorageService.resolveCoverVariant(media.coverWorkId(), CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.LG));
        if (p.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(new FileSystemResource(p.get()));
    }

    private PublicSharesRecord requireUnlockedShare(String slug, HttpServletRequest req) {
        PublicSharesRecord share = shareService.requireActiveShare(slug);
        String cookie = SessionService.extractCookie(req, shareService.unlockCookieName(slug));
        if (!shareService.isUnlocked(share, cookie)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Share link requires password unlock");
        }
        return share;
    }

    private void attachUnlockCookie(String slug, String token, HttpServletRequest req, HttpServletResponse resp) {
        ResponseCookie cookie = ResponseCookie.from(shareService.unlockCookieName(slug), token)
                .httpOnly(true)
                .secure(req.isSecure())
                .sameSite("Lax")
                .path("/share/" + slug)
                .maxAge(Duration.ofDays(7))
                .build();
        resp.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
