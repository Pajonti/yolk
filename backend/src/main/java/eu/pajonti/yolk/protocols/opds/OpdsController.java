package eu.pajonti.yolk.protocols.opds;

import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.ProtocolCredentialsRecord;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.Condition;
import org.jooq.impl.DSL;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.nio.file.Path;
import java.util.Optional;

/**
 * OPDS 1.2 + OpenSearch endpoints (/opds/**).
 */
@RestController
@RequestMapping("/opds")
public class OpdsController {

    private final OpdsFeedService feedService;
    private final ReaderFileResolver fileResolver;
    private final CoverStorageService coverStorageService;

    public OpdsController(
            OpdsFeedService feedService,
            ReaderFileResolver fileResolver,
            CoverStorageService coverStorageService
    ) {
        this.feedService = feedService;
        this.fileResolver = fileResolver;
        this.coverStorageService = coverStorageService;
    }

    @GetMapping(value = {"", "/", "/v1.2/catalog"}, produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> root(
            @AuthenticationPrincipal YolkPrincipal principal,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildRootFeed(principal, cred(req), baseUrl(req)));
    }

    @GetMapping(value = "/opensearch.xml", produces = OpdsFeedService.MIME_OPENSEARCH)
    public ResponseEntity<String> openSearch(HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_OPENSEARCH, feedService.buildOpenSearchXml(baseUrl(req)));
    }

    @GetMapping(value = "/recent", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> recent(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:opds:recent", "Recent Additions", "/opds/recent", null, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/popular", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> popular(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:opds:popular", "Popular / In Progress", "/opds/popular", null, "popular", false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/top-rated", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> topRated(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:opds:top-rated", "Top Rated", "/opds/top-rated", null, "rating_desc", false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/random", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> random(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:opds:random", "Random Selection", "/opds/random", null, null, true, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/search", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> search(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildSearchFeed(principal, cred(req), q, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/libraries", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> libraries(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildLibrariesNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/libraries/{libraryId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> libraryWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String libraryId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:lib:" + libraryId, "Library", "/opds/libraries/" + libraryId,
                Works.WORKS.LIBRARY_ID.eq(libraryId), sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/authors", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> authors(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildAuthorsNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/authors/{authorId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> authorWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String authorId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        Condition cond = DSL.exists(DSL.selectOne().from(WorkContributors.WORK_CONTRIBUTORS)
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(Works.WORKS.ID)
                        .and(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(authorId))));
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:author:" + authorId, "Author", "/opds/authors/" + authorId, cond, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/series", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> series(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildSeriesNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/series/{seriesId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> seriesWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String seriesId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        Condition cond = DSL.exists(DSL.selectOne().from(WorkSeries.WORK_SERIES)
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID)
                        .and(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId))));
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:series:" + seriesId, "Series", "/opds/series/" + seriesId, cond, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/genres", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> genres(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildTaxonomyNav(principal, "CATEGORY", "Genres", "/opds/genres", baseUrl(req)));
    }

    @GetMapping(value = "/genres/{taxId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> genreWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String taxId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        Condition cond = DSL.exists(DSL.selectOne().from(WorkTaxonomies.WORK_TAXONOMIES)
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                        .and(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(taxId))));
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:genre:" + taxId, "Genre", "/opds/genres/" + taxId, cond, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/tags", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> tags(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildTaxonomyNav(principal, "TAG", "Tags", "/opds/tags", baseUrl(req)));
    }

    @GetMapping(value = "/tags/{taxId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> tagWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String taxId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        Condition cond = DSL.exists(DSL.selectOne().from(WorkTaxonomies.WORK_TAXONOMIES)
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                        .and(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(taxId))));
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:tag:" + taxId, "Tag", "/opds/tags/" + taxId, cond, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/languages", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> languages(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildLanguagesNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/languages/{lang}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> languageWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String lang,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:lang:" + lang, "Language: " + lang, "/opds/languages/" + lang,
                Works.WORKS.LANGUAGE.eq(lang), sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/formats", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> formats(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildFormatsNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/formats/{fmt}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> formatWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String fmt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) String sort,
            HttpServletRequest req
    ) {
        Condition cond = DSL.exists(DSL.selectOne().from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID)
                        .and(MediaFiles.MEDIA_FILES.FILE_TYPE.equalIgnoreCase(fmt))
                        .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))));
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildAcquisitionFeed(
                principal, cred(req), "urn:yolk:fmt:" + fmt, "Format: " + fmt, "/opds/formats/" + fmt, cond, sort, false, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/shelves", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> shelves(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildShelvesNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/shelves/{shelfId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> shelfWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String shelfId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildShelfFeed(principal, cred(req), shelfId, page, size, baseUrl(req)));
    }

    @GetMapping(value = "/magic-shelves", produces = OpdsFeedService.MIME_NAV)
    public ResponseEntity<String> magicShelves(@AuthenticationPrincipal YolkPrincipal principal, HttpServletRequest req) {
        return xml(OpdsFeedService.MIME_NAV, feedService.buildMagicShelvesNav(principal, baseUrl(req)));
    }

    @GetMapping(value = "/magic-shelves/{shelfId}", produces = OpdsFeedService.MIME_ACQ)
    public ResponseEntity<String> magicShelfWorks(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String shelfId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpServletRequest req
    ) {
        return xml(OpdsFeedService.MIME_ACQ, feedService.buildMagicShelfFeed(principal, cred(req), shelfId, page, size, baseUrl(req)));
    }

    @GetMapping("/download/{fileId}")
    public ResponseEntity<Resource> download(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String fileId
    ) {
        var resolved = fileResolver.resolveForRead(principal, fileId);
        String mime = OpdsFeedService.mimeForFormat(resolved.file().getFileType());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mime))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(resolved.diskPath().getFileName().toString()).build().toString())
                .body(new FileSystemResource(resolved.diskPath()));
    }

    @GetMapping("/covers/{workId}")
    public ResponseEntity<Resource> cover(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String workId
    ) {
        fileResolver.assertWorkVisible(principal, workId);
        Optional<Path> p = coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.MD)
                .or(() -> coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.MD));
        if (p.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(new FileSystemResource(p.get()));
    }

    private static ResponseEntity<String> xml(String mediaType, String body) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, mediaType).body(body);
    }

    private static ProtocolCredentialsRecord cred(HttpServletRequest req) {
        return (ProtocolCredentialsRecord) req.getAttribute(OpdsSecurityConfig.ATTR_OPDS_CREDENTIAL);
    }

    private static String baseUrl(HttpServletRequest req) {
        return ServletUriComponentsBuilder.fromRequestUri(req).replacePath("").replaceQuery(null).build().toUriString();
    }
}
