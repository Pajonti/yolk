package eu.pajonti.yolk.protocols.kobo;

import eu.pajonti.yolk.jooq.tables.records.KoboUserSettingsRecord;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * Full Kobo Sync protocol endpoints (/api/kobo/{token}/**).
 * Defaults to 100% offline mode (proxy_enabled=0) and optionally proxies unmatched store requests
 * through SsrfGuard.Policy.STRICT when proxy_enabled=1.
 */
@RestController
@RequestMapping("/api/kobo/{token}")
public class KoboSyncController {

    private final KoboSyncService koboSyncService;
    private final CoverStorageService coverStorageService;
    private final ReaderFileResolver fileResolver;

    public KoboSyncController(
            KoboSyncService koboSyncService,
            CoverStorageService coverStorageService,
            ReaderFileResolver fileResolver
    ) {
        this.koboSyncService = koboSyncService;
        this.coverStorageService = coverStorageService;
        this.fileResolver = fileResolver;
    }

    // -------------------------------------------------------------------------
    // Offline Auth & Initialization Stubs (with optional Kobo Store Proxy)
    // -------------------------------------------------------------------------

    @PostMapping({"/v1/auth/device", "/v1/auth/refresh", "/v1/auth/add-device"})
    public ResponseEntity<?> authDevice(
            @PathVariable String token,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest req
    ) {
        KoboUserSettingsRecord settings = getSettings(req);
        var proxied = koboSyncService.proxyToKoboStore(settings, extractSubPath(req, token), req.getQueryString(), HttpMethod.POST, rawBody);
        if (proxied.isPresent()) return proxied.get();

        return ResponseEntity.ok(Map.of(
                "AccessToken", "yolk-offline-access-" + token.substring(0, Math.min(8, token.length())),
                "RefreshToken", "yolk-offline-refresh-" + token.substring(0, Math.min(8, token.length())),
                "TokenType", "Bearer",
                "TrackingId", UUID.randomUUID().toString(),
                "UserKey", UUID.randomUUID().toString()
        ));
    }

    @GetMapping("/v1/initialization")
    public ResponseEntity<Map<String, Object>> initialization(
            @PathVariable String token,
            HttpServletRequest req
    ) {
        String baseApiUrl = buildBaseApiUrl(req, token);
        return ResponseEntity.ok(koboSyncService.buildInitializationResponse(baseApiUrl));
    }

    @GetMapping("/v1/user/profile")
    public ResponseEntity<?> userProfile(
            @PathVariable String token,
            @AuthenticationPrincipal YolkPrincipal principal,
            HttpServletRequest req
    ) {
        var proxied = koboSyncService.proxyToKoboStore(getSettings(req), "/v1/user/profile", req.getQueryString(), HttpMethod.GET, null);
        if (proxied.isPresent()) return proxied.get();
        return ResponseEntity.ok(Map.of(
                "UserKey", principal.userId(),
                "UserName", principal.username(),
                "DisplayName", principal.username(),
                "Country", "US",
                "Language", "en"
        ));
    }

    @GetMapping({"/v1/deals", "/v1/user/wishlist", "/v1/user/recommendations", "/v1/analytics/gettests"})
    public ResponseEntity<?> offlineEmptyCollections(@PathVariable String token, HttpServletRequest req) {
        var proxied = koboSyncService.proxyToKoboStore(getSettings(req), extractSubPath(req, token), req.getQueryString(), HttpMethod.GET, null);
        if (proxied.isPresent()) return proxied.get();
        return ResponseEntity.ok(Map.of("Items", List.of(), "Result", "Success"));
    }

    @GetMapping("/v1/auth/.well-known/openid-configuration")
    public ResponseEntity<Map<String, Object>> oidcStub(@PathVariable String token, HttpServletRequest req) {
        String base = buildBaseApiUrl(req, token);
        return ResponseEntity.ok(Map.of(
                "issuer", base,
                "token_endpoint", base + "/v1/auth/refresh",
                "authorization_endpoint", base + "/v1/auth/device"
        ));
    }

    // -------------------------------------------------------------------------
    // Incremental Library Sync, Download, Covers & 2-Way Delete
    // -------------------------------------------------------------------------

    @GetMapping("/v1/library/sync")
    public ResponseEntity<List<Map<String, Object>>> librarySync(
            @PathVariable String token,
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestHeader(value = "x-kobo-synctoken", required = false) String syncToken,
            HttpServletRequest req
    ) {
        KoboUserSettingsRecord settings = getSettings(req);
        String baseApiUrl = buildBaseApiUrl(req, token);
        KoboSyncService.KoboSyncOutput output = koboSyncService.performIncrementalSync(principal, settings, syncToken, baseApiUrl);
        return ResponseEntity.ok()
                .header("x-kobo-synctoken", output.syncToken())
                .header("x-kobo-sync", "done")
                .body(output.entitlements());
    }

    @GetMapping("/v1/library/{workId}/download")
    public ResponseEntity<Resource> downloadBook(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId,
            HttpServletRequest req
    ) throws IOException {
        KoboSyncService.KoboDownloadFile file = koboSyncService.resolveDownloadFile(principal, getSettings(req), workId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mediaType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName()).build().toString())
                .header("X-Yolk-Kepub-Converted", String.valueOf(file.kepubConverted()))
                .body(new FileSystemResource(file.path()));
    }

    @DeleteMapping("/v1/library/{workId}")
    public ResponseEntity<Void> deleteFromDevice(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        koboSyncService.deleteEntitlementFromDevice(principal, workId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/v1/covers/{workId}/**")
    public ResponseEntity<Resource> coverImage(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        fileResolver.assertWorkVisible(principal, workId);
        Optional<Path> cover = coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.LG)
                .or(() -> coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.LG));
        if (cover.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofDays(7)))
                .body(new FileSystemResource(cover.get()));
    }

    // -------------------------------------------------------------------------
    // Reading State, Ratings, Tags & v3 Annotations
    // -------------------------------------------------------------------------

    @GetMapping("/v1/library/{workId}/state")
    public ResponseEntity<List<Map<String, Object>>> getReadingState(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        return ResponseEntity.ok(koboSyncService.getReadingState(principal, workId));
    }

    @PutMapping("/v1/library/{workId}/state")
    public ResponseEntity<Map<String, Object>> putReadingState(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        return ResponseEntity.ok(koboSyncService.updateReadingState(principal, getSettings(req), workId, body));
    }

    @PostMapping("/v1/library/{workId}/rating")
    public ResponseEntity<Map<String, Object>> postRating(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId,
            @RequestBody Map<String, Object> body
    ) {
        Object rObj = body.getOrDefault("Rating", body.getOrDefault("rating", 0));
        int rating = rObj instanceof Number n ? n.intValue() : Integer.parseInt(rObj.toString());
        return ResponseEntity.ok(koboSyncService.submitRating(principal, workId, rating));
    }

    @GetMapping("/v1/library/tags")
    public ResponseEntity<List<Map<String, Object>>> listTags(@AuthenticationPrincipal YolkPrincipal principal) {
        return ResponseEntity.ok(koboSyncService.listTags(principal));
    }

    @PostMapping("/v1/library/tags")
    public ResponseEntity<Map<String, Object>> createTag(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody Map<String, Object> body
    ) {
        String name = body.get("Name") != null ? body.get("Name").toString() : null;
        List<String> items = extractTagRevisionIds(body.get("Items"));
        return ResponseEntity.status(HttpStatus.CREATED).body(koboSyncService.createTag(principal, name, items));
    }

    @PostMapping("/v1/library/tags/{tagId}/items")
    public ResponseEntity<Map<String, Object>> addTagItems(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String tagId,
            @RequestBody Map<String, Object> body
    ) {
        koboSyncService.addItemsToTag(principal, tagId, extractTagRevisionIds(body.get("Items")));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("Result", "Success", "Timestamp", Instant.now().toString()));
    }

    @PostMapping("/v1/library/tags/{tagId}/items/delete")
    public ResponseEntity<Map<String, Object>> removeTagItems(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String tagId,
            @RequestBody Map<String, Object> body
    ) {
        koboSyncService.removeItemsFromTag(principal, tagId, extractTagRevisionIds(body.get("Items")));
        return ResponseEntity.ok(Map.of("Result", "Success"));
    }

    @PatchMapping("/v3/content/{workId}/annotations")
    public ResponseEntity<Map<String, Object>> patchAnnotations(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId,
            @RequestBody Map<String, Object> body
    ) {
        return ResponseEntity.ok(koboSyncService.syncAnnotations(principal, workId, body));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static KoboUserSettingsRecord getSettings(HttpServletRequest req) {
        return (KoboUserSettingsRecord) req.getAttribute(KoboSecurityConfig.ATTR_KOBO_SETTINGS);
    }

    private static String buildBaseApiUrl(HttpServletRequest req, String token) {
        String base = ServletUriComponentsBuilder.fromRequestUri(req)
                .replacePath("/api/kobo/" + token)
                .replaceQuery(null)
                .build()
                .toUriString();
        return base;
    }

    private static String extractSubPath(HttpServletRequest req, String token) {
        String prefix = "/api/kobo/" + token;
        String uri = req.getRequestURI();
        int idx = uri.indexOf(prefix);
        return idx >= 0 ? uri.substring(idx + prefix.length()) : uri;
    }

    private static List<String> extractTagRevisionIds(Object rawItems) {
        if (!(rawItems instanceof List<?> list)) return List.of();
        List<String> ids = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                Object rev = m.get("RevisionId");
                if (rev != null && !rev.toString().isBlank()) ids.add(rev.toString());
            }
        }
        return ids;
    }
}
