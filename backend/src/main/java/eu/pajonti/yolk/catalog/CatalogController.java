package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.CursorPage;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class CatalogController {

    public record BulkZipRequest(List<String> workIds) {}
    public record CoverUrlRequest(String url, String slot) {}
    public record GenerateCoverRequest(String slot, String style) {}

    private final CatalogService catalogService;
    private final CatalogSecurityScope securityScope;
    private final CoverStorageService coverStorage;
    private final SettingsRegistry settingsRegistry;
    private final AuditService auditService;
    private final DSLContext writeDsl;
    private final DSLContext readDsl;

    public CatalogController(
            CatalogService catalogService,
            CatalogSecurityScope securityScope,
            CoverStorageService coverStorage,
            SettingsRegistry settingsRegistry,
            AuditService auditService,
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.catalogService = catalogService;
        this.securityScope = securityScope;
        this.coverStorage = coverStorage;
        this.settingsRegistry = settingsRegistry;
        this.auditService = auditService;
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
    }

    @GetMapping("/works")
    public CursorPage<CatalogService.WorkCardView> listWorks(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String libraryId,
            @RequestParam(required = false) String mediaMode,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String excludeCategory,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String excludeTag,
            @RequestParam(required = false) String mood,
            @RequestParam(required = false) String authorId,
            @RequestParam(required = false) String seriesId,
            @RequestParam(required = false) String readStatus,
            @RequestParam(required = false) Boolean unshelved,
            @RequestParam(required = false) Boolean missingOnly,
            @RequestParam(required = false) String missingField,
            @RequestParam(defaultValue = "added_at") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir,
            @RequestParam(required = false) String randomSeed,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "40") int limit
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return catalogService.queryWorks(principal, new CatalogService.CatalogFilter(
                q, libraryId, mediaMode, format, language, category, excludeCategory, tag, excludeTag, mood,
                authorId, seriesId, readStatus, unshelved, missingOnly, missingField,
                sortBy, sortDir, randomSeed, cursor, limit
        ));
    }

    @GetMapping("/works/facets")
    public CatalogService.CatalogFacets facets(@RequestParam(required = false) String libraryId) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return catalogService.computeFacets(principal, libraryId);
    }

    @GetMapping("/search")
    public Map<String, Object> unifiedSearch(@RequestParam String q) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return catalogService.unifiedCommandSearch(principal, q);
    }

    @GetMapping("/works/{id}")
    public CatalogService.WorkDetailView getWork(@PathVariable String id) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return catalogService.getWorkDetail(principal, id);
    }

    @PatchMapping("/works/{id}")
    public CatalogService.WorkDetailView updateWork(
            @PathVariable String id,
            @RequestBody CatalogService.UpdateWorkInput input,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        CatalogService.WorkDetailView updated = catalogService.updateWork(actor, id, input);
        auditService.record(AuditAction.WORK_UPDATED, "INFO", actor, "WORK", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("title", updated.card().title()));
        return updated;
    }

    @DeleteMapping("/works/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteWork(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean hard,
            @RequestParam(defaultValue = "false") boolean deleteDisk,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_DELETE_BOOK);
        catalogService.deleteWork(id, hard, deleteDisk);
        auditService.record(AuditAction.WORK_DELETED, "WARN", actor, "WORK", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("hard", hard, "deleteDisk", deleteDisk));
    }

    @PostMapping("/works/bulk")
    public Map<String, Object> bulkAction(@RequestBody CatalogService.BulkWorksRequest req) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_BULK_EDIT);
        return catalogService.executeBulk(actor, req);
    }

    @PostMapping("/works/bulk/download-zip")
    public void bulkDownloadZip(@RequestBody BulkZipRequest req, HttpServletResponse resp) throws IOException {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_DOWNLOAD);
        resp.setContentType("application/zip");
        resp.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk-selection.zip\"");
        catalogService.streamBulkZip(actor, req.workIds(), resp.getOutputStream());
    }

    @GetMapping("/covers/{workId}")
    public ResponseEntity<Resource> getCover(
            @PathVariable String workId,
            @RequestParam(defaultValue = "book") String slot,
            @RequestParam(defaultValue = "md") String size
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        boolean visible = readDsl.fetchExists(
                readDsl.selectOne().from(Works.WORKS)
                        .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal)))
        );
        if (!visible) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cover not found");
        }
        CoverStorageService.CoverSlot coverSlot = "audio".equalsIgnoreCase(slot)
                ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK;
        CoverStorageService.CoverSize coverSize = switch (size.toLowerCase()) {
            case "og" -> CoverStorageService.CoverSize.OG;
            case "lg" -> CoverStorageService.CoverSize.LG;
            case "sm" -> CoverStorageService.CoverSize.SM;
            default -> CoverStorageService.CoverSize.MD;
        };
        Path file = coverStorage.resolveCoverVariant(workId, coverSlot, coverSize)
                .or(() -> coverStorage.resolveCoverVariant(workId,
                        coverSlot == CoverStorageService.CoverSlot.BOOK ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK,
                        coverSize))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Cover not found"));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .body(new FileSystemResource(file));
    }

    @PostMapping(value = "/works/{workId}/cover", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> uploadCover(
            @PathVariable String workId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "book") String slot,
            @RequestParam(required = false) Boolean smartCrop
    ) throws IOException {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        CoverStorageService.CoverSlot coverSlot = "audio".equalsIgnoreCase(slot)
                ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK;
        boolean crop = smartCrop != null ? smartCrop : settingsRegistry.getBoolean("covers.smart_crop_enabled");
        CoverStorageService.StoredCover stored = coverStorage.storeCoverBytes(workId, coverSlot, file.getBytes(), crop);
        persistCoverHash(workId, coverSlot, stored);
        return Map.of("hash", stored.hash(), "slot", coverSlot.prefix());
    }

    @PostMapping("/works/{workId}/cover/smart-crop")
    public Map<String, String> smartCropCover(
            @PathVariable String workId,
            @RequestParam(defaultValue = "book") String slot
    ) throws IOException {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        CoverStorageService.CoverSlot coverSlot = "audio".equalsIgnoreCase(slot)
                ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK;
        CoverStorageService.StoredCover stored = coverStorage.smartCropExistingCover(workId, coverSlot);
        persistCoverHash(workId, coverSlot, stored);
        return Map.of("hash", stored.hash(), "slot", coverSlot.prefix());
    }

    @PostMapping("/works/{workId}/cover/generate")
    public Map<String, String> generateProceduralCover(
            @PathVariable String workId,
            @RequestBody(required = false) GenerateCoverRequest req
    ) throws IOException {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        CatalogService.WorkDetailView detail = catalogService.getWorkDetail(actor, workId);
        CoverStorageService.CoverSlot coverSlot = (req != null && "audio".equalsIgnoreCase(req.slot()))
                ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK;
        String author = detail.card().authors().isEmpty() ? "" : String.join(", ", detail.card().authors());
        String series = detail.series().isEmpty() ? "" : detail.series().getFirst().title();
        CoverStorageService.StoredCover stored = coverStorage.generateProceduralCover(
                workId, coverSlot, detail.card().title(), author, series, req != null ? req.style() : null
        );
        persistCoverHash(workId, coverSlot, stored);
        return Map.of("hash", stored.hash(), "slot", coverSlot.prefix());
    }

    @PostMapping("/works/{workId}/cover-url")
    public Map<String, String> importCoverFromUrl(@PathVariable String workId, @RequestBody CoverUrlRequest req) throws IOException {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        CoverStorageService.CoverSlot coverSlot = "audio".equalsIgnoreCase(req.slot())
                ? CoverStorageService.CoverSlot.AUDIO : CoverStorageService.CoverSlot.BOOK;
        CoverStorageService.StoredCover stored = coverStorage.downloadAndStoreCover(workId, coverSlot, req.url());
        persistCoverHash(workId, coverSlot, stored);
        return Map.of("hash", stored.hash(), "slot", coverSlot.prefix());
    }

    @GetMapping("/series")
    public List<CatalogService.SeriesSummaryView> listSeries() {
        return catalogService.listSeries(AuthContext.requireAuthenticated());
    }

    @GetMapping("/series/{id}")
    public Map<String, Object> getSeries(@PathVariable String id) {
        return catalogService.getSeriesDetail(AuthContext.requireAuthenticated(), id);
    }

    @GetMapping("/covers/series/{seriesId}")
    public ResponseEntity<Resource> getSeriesMosaic(@PathVariable String seriesId) {
        AuthContext.requireAuthenticated();
        List<String> workIds = readDsl.select(WorkSeries.WORK_SERIES.WORK_ID)
                .from(WorkSeries.WORK_SERIES)
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId))
                .orderBy(WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast())
                .limit(4)
                .fetchInto(String.class);
        Path mosaic = coverStorage.buildOrGetSeriesMosaic(seriesId, workIds)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Series mosaic unavailable"));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(6)).cachePublic())
                .body(new FileSystemResource(mosaic));
    }

    @GetMapping("/contributors")
    public List<CatalogService.ContributorSummaryView> listContributors(@RequestParam(required = false) String kind) {
        return catalogService.listContributors(AuthContext.requireAuthenticated(), kind);
    }

    @GetMapping("/contributors/{id}")
    public Map<String, Object> getContributor(@PathVariable String id) {
        return catalogService.getContributorDetail(AuthContext.requireAuthenticated(), id);
    }

    private void persistCoverHash(String workId, CoverStorageService.CoverSlot slot, CoverStorageService.StoredCover stored) {
        if (slot == CoverStorageService.CoverSlot.AUDIO) {
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.AUDIO_COVER_PATH, stored.relativePath())
                    .set(Works.WORKS.AUDIO_COVER_HASH, stored.hash())
                    .where(Works.WORKS.ID.eq(workId)).execute();
        } else {
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.BOOK_COVER_PATH, stored.relativePath())
                    .set(Works.WORKS.BOOK_COVER_HASH, stored.hash())
                    .where(Works.WORKS.ID.eq(workId)).execute();
        }
    }
}
