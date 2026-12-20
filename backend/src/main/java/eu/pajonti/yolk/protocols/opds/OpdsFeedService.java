package eu.pajonti.yolk.protocols.opds;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.MagicShelvesRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.ProtocolCredentialsRecord;
import eu.pajonti.yolk.jooq.tables.records.ShelvesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.protocols.koreader.ProtocolCredentialService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.SortField;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * OPDS 1.2 Atom XML feed generator (REQ-12-03):
 * - Customizable root navigation menu from protocol_credentials.opds_menu_json.
 * - 9 configurable sort orders per OPDS account (or ?sort= override).
 * - Full catalog facets: Recent, Popular, Top Rated, Random, Libraries, Authors, Series,
 *   Genres, Tags, Languages, Formats, Shelves (opds_exposed=1), Magic Shelves (opds_exposed=1),
 *   and FTS5 OpenSearch.
 * - Enforces CatalogSecurityScope everywhere.
 */
@Service
public class OpdsFeedService {

    public static final String MIME_NAV = "application/atom+xml;profile=opds-catalog;kind=navigation;charset=utf-8";
    public static final String MIME_ACQ = "application/atom+xml;profile=opds-catalog;kind=acquisition;charset=utf-8";
    public static final String MIME_OPENSEARCH = "application/opensearchdescription+xml;charset=utf-8";

    private record NavItem(String id, String title, String summary, String href, boolean acquisition) {}

    private static final Map<String, NavItem> MENU_CATALOG = buildMenuCatalog();

    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;
    private final LibraryService libraryService;
    private final MagicShelfService magicShelfService;
    private final ProtocolCredentialService credentialService;

    public OpdsFeedService(
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogSecurityScope securityScope,
            LibraryService libraryService,
            MagicShelfService magicShelfService,
            ProtocolCredentialService credentialService
    ) {
        this.readDsl = readDsl;
        this.securityScope = securityScope;
        this.libraryService = libraryService;
        this.magicShelfService = magicShelfService;
        this.credentialService = credentialService;
    }

    public String buildOpenSearchXml(String baseUrl) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/">
                  <ShortName>Yolk</ShortName>
                  <Description>Search your Yolk library catalog</Description>
                  <InputEncoding>UTF-8</InputEncoding>
                  <OutputEncoding>UTF-8</OutputEncoding>
                  <Url type="application/atom+xml;profile=opds-catalog;kind=acquisition" template="%s/opds/search?q={searchTerms}"/>
                </OpenSearchDescription>
                """.formatted(esc(baseUrl));
    }

    public String buildRootFeed(YolkPrincipal principal, ProtocolCredentialsRecord cred, String baseUrl) {
        List<String> keys = credentialService.parseMenu(cred);
        List<NavItem> items = new ArrayList<>();
        for (String key : keys) {
            NavItem item = MENU_CATALOG.get(key);
            if (item != null) items.add(item);
        }
        if (items.isEmpty()) {
            items.addAll(MENU_CATALOG.values());
        }
        return renderNavigationFeed("urn:yolk:opds:root", "Yolk Catalog", baseUrl + "/opds", baseUrl, items);
    }

    public String buildLibrariesNav(YolkPrincipal principal, String baseUrl) {
        Set<String> ids = libraryService.resolveAccessibleLibraryIds(principal);
        List<NavItem> items = new ArrayList<>();
        if (!ids.isEmpty()) {
            var libs = readDsl.selectFrom(Libraries.LIBRARIES)
                    .where(Libraries.LIBRARIES.ID.in(ids))
                    .orderBy(Libraries.LIBRARIES.NAME.asc())
                    .fetch();
            for (var lib : libs) {
                items.add(new NavItem("urn:yolk:lib:" + lib.getId(), lib.getName(), lib.getMediaType(), "/opds/libraries/" + lib.getId(), true));
            }
        }
        return renderNavigationFeed("urn:yolk:opds:libraries", "Libraries", baseUrl + "/opds/libraries", baseUrl, items);
    }

    public String buildAuthorsNav(YolkPrincipal principal, String baseUrl) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, DSL.countDistinct(Works.WORKS.ID))
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                .where(visible)
                .groupBy(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME)
                .orderBy(Contributors.CONTRIBUTORS.NAME.asc())
                .limit(250)
                .fetch();
        List<NavItem> items = rows.stream()
                .map(r -> new NavItem("urn:yolk:author:" + r.value1(), r.value2(), r.value3() + " books", "/opds/authors/" + r.value1(), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:authors", "Authors", baseUrl + "/opds/authors", baseUrl, items);
    }

    public String buildSeriesNav(YolkPrincipal principal, String baseUrl) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(Series.SERIES.ID, Series.SERIES.TITLE, DSL.countDistinct(Works.WORKS.ID))
                .from(Series.SERIES)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .where(visible)
                .groupBy(Series.SERIES.ID, Series.SERIES.TITLE)
                .orderBy(Series.SERIES.TITLE.asc())
                .limit(250)
                .fetch();
        List<NavItem> items = rows.stream()
                .map(r -> new NavItem("urn:yolk:series:" + r.value1(), r.value2(), r.value3() + " books", "/opds/series/" + r.value1(), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:series", "Series", baseUrl + "/opds/series", baseUrl, items);
    }

    public String buildTaxonomyNav(YolkPrincipal principal, String kind, String title, String pathPrefix, String baseUrl) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(Taxonomies.TAXONOMIES.ID, Taxonomies.TAXONOMIES.NAME, DSL.countDistinct(Works.WORKS.ID))
                .from(Taxonomies.TAXONOMIES)
                .join(WorkTaxonomies.WORK_TAXONOMIES).on(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(Taxonomies.TAXONOMIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID))
                .where(visible.and(Taxonomies.TAXONOMIES.KIND.eq(kind)))
                .groupBy(Taxonomies.TAXONOMIES.ID, Taxonomies.TAXONOMIES.NAME)
                .orderBy(Taxonomies.TAXONOMIES.NAME.asc())
                .limit(250)
                .fetch();
        List<NavItem> items = rows.stream()
                .map(r -> new NavItem("urn:yolk:tax:" + r.value1(), r.value2(), r.value3() + " books", pathPrefix + "/" + r.value1(), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:" + kind.toLowerCase(Locale.ROOT), title, baseUrl + pathPrefix, baseUrl, items);
    }

    public String buildLanguagesNav(YolkPrincipal principal, String baseUrl) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(Works.WORKS.LANGUAGE, DSL.count())
                .from(Works.WORKS)
                .where(visible.and(Works.WORKS.LANGUAGE.isNotNull()).and(Works.WORKS.LANGUAGE.ne("")))
                .groupBy(Works.WORKS.LANGUAGE)
                .orderBy(Works.WORKS.LANGUAGE.asc())
                .fetch();
        List<NavItem> items = rows.stream()
                .map(r -> new NavItem("urn:yolk:lang:" + r.value1(), r.value1().toUpperCase(Locale.ROOT), r.value2() + " books", "/opds/languages/" + urlEnc(r.value1()), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:languages", "Languages", baseUrl + "/opds/languages", baseUrl, items);
    }

    public String buildFormatsNav(YolkPrincipal principal, String baseUrl) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(MediaFiles.MEDIA_FILES.FILE_TYPE, DSL.countDistinct(Works.WORKS.ID))
                .from(MediaFiles.MEDIA_FILES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(MediaFiles.MEDIA_FILES.WORK_ID))
                .where(visible.and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .groupBy(MediaFiles.MEDIA_FILES.FILE_TYPE)
                .orderBy(MediaFiles.MEDIA_FILES.FILE_TYPE.asc())
                .fetch();
        List<NavItem> items = rows.stream()
                .map(r -> new NavItem("urn:yolk:fmt:" + r.value1(), r.value1(), r.value2() + " books", "/opds/formats/" + urlEnc(r.value1()), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:formats", "Formats", baseUrl + "/opds/formats", baseUrl, items);
    }

    public String buildShelvesNav(YolkPrincipal principal, String baseUrl) {
        List<ShelvesRecord> shelves = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.OPDS_EXPOSED.eq(1))
                .and(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .fetch();
        List<NavItem> items = shelves.stream()
                .map(s -> new NavItem("urn:yolk:shelf:" + s.getId(), s.getName(), s.getDescription() != null ? s.getDescription() : "Shelf", "/opds/shelves/" + s.getId(), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:shelves", "Shelves", baseUrl + "/opds/shelves", baseUrl, items);
    }

    public String buildMagicShelvesNav(YolkPrincipal principal, String baseUrl) {
        List<MagicShelvesRecord> shelves = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.OPDS_EXPOSED.eq(1))
                .and(MagicShelves.MAGIC_SHELVES.USER_ID.eq(principal.userId())
                        .or(MagicShelves.MAGIC_SHELVES.IS_PUBLIC.eq(1))
                        .or(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1)))
                .orderBy(MagicShelves.MAGIC_SHELVES.NAME.asc())
                .fetch();
        List<NavItem> items = shelves.stream()
                .map(s -> new NavItem("urn:yolk:magic:" + s.getId(), s.getName(), s.getDescription() != null ? s.getDescription() : "Magic Shelf", "/opds/magic-shelves/" + s.getId(), true))
                .toList();
        return renderNavigationFeed("urn:yolk:opds:magic-shelves", "Magic Shelves", baseUrl + "/opds/magic-shelves", baseUrl, items);
    }

    // -------------------------------------------------------------------------
    // Acquisition Feeds
    // -------------------------------------------------------------------------

    public String buildAcquisitionFeed(
            YolkPrincipal principal,
            ProtocolCredentialsRecord cred,
            String feedId,
            String title,
            String selfPath,
            Condition extraCondition,
            String explicitSort,
            boolean randomOrder,
            int page,
            int size,
            String baseUrl
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size <= 0 ? 25 : size, 1, 100);
        String sortKey = resolveEffectiveSort(explicitSort, cred);
        Condition fullCond = securityScope.visibleWorksCondition(principal).and(extraCondition == null ? DSL.trueCondition() : extraCondition);

        List<WorksRecord> rows;
        boolean hasNext;
        if (randomOrder) {
            List<WorksRecord> all = readDsl.selectFrom(Works.WORKS).where(fullCond).fetch();
            all.sort(Comparator.comparingInt(w -> (w.getId() + ":opds").hashCode()));
            int start = Math.min(safePage * safeSize, all.size());
            int end = Math.min(start + safeSize, all.size());
            rows = all.subList(start, end);
            hasNext = end < all.size();
        } else if ("author_asc".equals(sortKey) || "author_desc".equals(sortKey)) {
            boolean desc = "author_desc".equals(sortKey);
            rows = readDsl.selectFrom(Works.WORKS)
                    .where(fullCond)
                    .orderBy(desc ? Works.WORKS.FTS_AUTHORS_TEXT.desc() : Works.WORKS.FTS_AUTHORS_TEXT.asc(), Works.WORKS.SORT_TITLE.asc())
                    .limit(safeSize + 1)
                    .offset(safePage * safeSize)
                    .fetch();
            hasNext = rows.size() > safeSize;
            if (hasNext) rows = rows.subList(0, safeSize);
        } else if ("rating_desc".equals(sortKey) || "popular".equals(sortKey)) {
            rows = readDsl.select(Works.WORKS.fields())
                    .from(Works.WORKS)
                    .leftJoin(UserWorkProgress.USER_WORK_PROGRESS)
                    .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                            .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId())))
                    .where(fullCond)
                    .orderBy("popular".equals(sortKey)
                            ? UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT.desc().nullsLast()
                            : UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING.desc().nullsLast(),
                            Works.WORKS.ADDED_AT.desc())
                    .limit(safeSize + 1)
                    .offset(safePage * safeSize)
                    .fetchInto(WorksRecord.class);
            hasNext = rows.size() > safeSize;
            if (hasNext) rows = rows.subList(0, safeSize);
        } else {
            List<SortField<?>> order = switch (sortKey) {
                case "added_asc" -> List.of(Works.WORKS.ADDED_AT.asc(), Works.WORKS.ID.asc());
                case "title_asc" -> List.of(Works.WORKS.SORT_TITLE.asc(), Works.WORKS.ID.asc());
                case "title_desc" -> List.of(Works.WORKS.SORT_TITLE.desc(), Works.WORKS.ID.desc());
                case "published_desc" -> List.of(Works.WORKS.PUBLISHED_YEAR.desc().nullsLast(), Works.WORKS.ID.desc());
                case "published_asc" -> List.of(Works.WORKS.PUBLISHED_YEAR.asc().nullsLast(), Works.WORKS.ID.asc());
                default -> List.of(Works.WORKS.ADDED_AT.desc(), Works.WORKS.ID.desc());
            };
            rows = readDsl.selectFrom(Works.WORKS)
                    .where(fullCond)
                    .orderBy(order)
                    .limit(safeSize + 1)
                    .offset(safePage * safeSize)
                    .fetch();
            hasNext = rows.size() > safeSize;
            if (hasNext) rows = rows.subList(0, safeSize);
        }

        return renderAcquisitionFeed(feedId, title, selfPath, baseUrl, safePage, safeSize, hasNext, rows);
    }

    public String buildSearchFeed(YolkPrincipal principal, ProtocolCredentialsRecord cred, String q, int page, int size, String baseUrl) {
        String fts = CatalogService.toFtsQuery(q == null ? "" : q);
        Condition cond;
        if (fts.isEmpty()) {
            cond = DSL.falseCondition();
        } else {
            List<String> matchedIds = readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ?", fts)
                    .getValues(0, String.class);
            cond = matchedIds.isEmpty() ? DSL.falseCondition() : Works.WORKS.ID.in(matchedIds);
        }
        return buildAcquisitionFeed(
                principal, cred, "urn:yolk:opds:search:" + (q == null ? "" : q),
                "Search: " + (q == null ? "" : q),
                "/opds/search?q=" + urlEnc(q == null ? "" : q),
                cond, null, false, page, size, baseUrl
        );
    }

    public String buildShelfFeed(YolkPrincipal principal, ProtocolCredentialsRecord cred, String shelfId, int page, int size, String baseUrl) {
        ShelvesRecord shelf = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.ID.eq(shelfId).and(Shelves.SHELVES.OPDS_EXPOSED.eq(1)))
                .and(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .fetchOne();
        if (shelf == null) {
            return renderAcquisitionFeed("urn:yolk:shelf:" + shelfId, "Shelf", "/opds/shelves/" + shelfId, baseUrl, 0, 25, false, List.of());
        }
        Condition cond = DSL.exists(
                DSL.selectOne().from(ShelfItems.SHELF_ITEMS)
                        .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID)))
        );
        return buildAcquisitionFeed(principal, cred, "urn:yolk:shelf:" + shelfId, shelf.getName(), "/opds/shelves/" + shelfId, cond, null, false, page, size, baseUrl);
    }

    public String buildMagicShelfFeed(YolkPrincipal principal, ProtocolCredentialsRecord cred, String shelfId, int page, int size, String baseUrl) {
        MagicShelvesRecord shelf = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.ID.eq(shelfId).and(MagicShelves.MAGIC_SHELVES.OPDS_EXPOSED.eq(1)))
                .and(MagicShelves.MAGIC_SHELVES.USER_ID.eq(principal.userId())
                        .or(MagicShelves.MAGIC_SHELVES.IS_PUBLIC.eq(1))
                        .or(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1)))
                .fetchOne();
        if (shelf == null) {
            return renderAcquisitionFeed("urn:yolk:magic:" + shelfId, "Magic Shelf", "/opds/magic-shelves/" + shelfId, baseUrl, 0, 25, false, List.of());
        }
        List<String> ids = magicShelfService.evaluateWorkIds(principal, shelfId);
        Condition cond = ids.isEmpty() ? DSL.falseCondition() : Works.WORKS.ID.in(ids);
        return buildAcquisitionFeed(principal, cred, "urn:yolk:magic:" + shelfId, shelf.getName(), "/opds/magic-shelves/" + shelfId, cond, null, false, page, size, baseUrl);
    }

    // -------------------------------------------------------------------------
    // Atom XML Renderers
    // -------------------------------------------------------------------------

    private String renderNavigationFeed(String id, String title, String selfHref, String baseUrl, List<NavItem> items) {
        String now = Instant.now().toString();
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<feed xmlns=\"http://www.w3.org/2005/Atom\" xmlns:opds=\"http://opds-spec.org/2010/catalog\">\n");
        sb.append("  <id>").append(esc(id)).append("</id>\n");
        sb.append("  <title>").append(esc(title)).append("</title>\n");
        sb.append("  <updated>").append(now).append("</updated>\n");
        sb.append("  <author><name>Yolk</name></author>\n");
        sb.append("  <link rel=\"self\" href=\"").append(esc(selfHref)).append("\" type=\"").append(MIME_NAV).append("\"/>\n");
        sb.append("  <link rel=\"start\" href=\"").append(esc(baseUrl)).append("/opds\" type=\"").append(MIME_NAV).append("\"/>\n");
        sb.append("  <link rel=\"search\" href=\"").append(esc(baseUrl)).append("/opds/opensearch.xml\" type=\"").append(MIME_OPENSEARCH).append("\"/>\n");
        for (NavItem item : items) {
            String linkType = item.acquisition() ? MIME_ACQ : MIME_NAV;
            sb.append("  <entry>\n");
            sb.append("    <title>").append(esc(item.title())).append("</title>\n");
            sb.append("    <id>").append(esc(item.id())).append("</id>\n");
            sb.append("    <updated>").append(now).append("</updated>\n");
            sb.append("    <content type=\"text\">").append(esc(item.summary())).append("</content>\n");
            sb.append("    <link rel=\"subsection\" href=\"").append(esc(baseUrl + item.href())).append("\" type=\"").append(linkType).append("\"/>\n");
            sb.append("  </entry>\n");
        }
        sb.append("</feed>\n");
        return sb.toString();
    }

    private String renderAcquisitionFeed(
            String id, String title, String selfPath, String baseUrl,
            int page, int size, boolean hasNext, List<WorksRecord> works
    ) {
        String now = Instant.now().toString();
        String sep = selfPath.contains("?") ? "&" : "?";
        String selfHref = baseUrl + selfPath + sep + "page=" + page + "&size=" + size;

        Map<String, List<String>> authorsByWork = new HashMap<>();
        Map<String, List<MediaFilesRecord>> filesByWork = new HashMap<>();
        if (!works.isEmpty()) {
            List<String> ids = works.stream().map(WorksRecord::getId).toList();
            readDsl.select(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, Contributors.CONTRIBUTORS.NAME)
                    .from(WorkContributors.WORK_CONTRIBUTORS)
                    .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.in(ids))
                    .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                    .forEach(r -> authorsByWork.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r.value2()));

            readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.in(ids))
                    .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                    .and(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED.eq(0))
                    .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                    .forEach(mf -> filesByWork.computeIfAbsent(mf.getWorkId(), k -> new ArrayList<>()).add(mf));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<feed xmlns=\"http://www.w3.org/2005/Atom\" xmlns:dc=\"http://purl.org/dc/terms/\" xmlns:opds=\"http://opds-spec.org/2010/catalog\">\n");
        sb.append("  <id>").append(esc(id)).append("</id>\n");
        sb.append("  <title>").append(esc(title)).append("</title>\n");
        sb.append("  <updated>").append(now).append("</updated>\n");
        sb.append("  <author><name>Yolk</name></author>\n");
        sb.append("  <link rel=\"self\" href=\"").append(esc(selfHref)).append("\" type=\"").append(MIME_ACQ).append("\"/>\n");
        sb.append("  <link rel=\"start\" href=\"").append(esc(baseUrl)).append("/opds\" type=\"").append(MIME_NAV).append("\"/>\n");
        sb.append("  <link rel=\"search\" href=\"").append(esc(baseUrl)).append("/opds/opensearch.xml\" type=\"").append(MIME_OPENSEARCH).append("\"/>\n");
        if (page > 0) {
            sb.append("  <link rel=\"previous\" href=\"").append(esc(baseUrl + selfPath + sep + "page=" + (page - 1) + "&size=" + size)).append("\" type=\"").append(MIME_ACQ).append("\"/>\n");
        }
        if (hasNext) {
            sb.append("  <link rel=\"next\" href=\"").append(esc(baseUrl + selfPath + sep + "page=" + (page + 1) + "&size=" + size)).append("\" type=\"").append(MIME_ACQ).append("\"/>\n");
        }

        for (WorksRecord w : works) {
            sb.append("  <entry>\n");
            sb.append("    <title>").append(esc(w.getTitle())).append("</title>\n");
            sb.append("    <id>urn:yolk:work:").append(esc(w.getId())).append("</id>\n");
            sb.append("    <updated>").append(esc(w.getUpdatedAt() != null ? w.getUpdatedAt() : now)).append("</updated>\n");
            List<String> authors = authorsByWork.getOrDefault(w.getId(), List.of());
            for (String a : authors) {
                sb.append("    <author><name>").append(esc(a)).append("</name></author>\n");
            }
            if (w.getLanguage() != null && !w.getLanguage().isBlank()) {
                sb.append("    <dc:language>").append(esc(w.getLanguage())).append("</dc:language>\n");
            }
            if (w.getPublisher() != null && !w.getPublisher().isBlank()) {
                sb.append("    <dc:publisher>").append(esc(w.getPublisher())).append("</dc:publisher>\n");
            }
            if (w.getPublishedDate() != null && !w.getPublishedDate().isBlank()) {
                sb.append("    <dc:issued>").append(esc(w.getPublishedDate())).append("</dc:issued>\n");
            }
            if (w.getDescription() != null && !w.getDescription().isBlank()) {
                sb.append("    <summary type=\"text\">").append(esc(w.getDescription())).append("</summary>\n");
            }
            if (w.getBookCoverHash() != null || w.getAudioCoverHash() != null) {
                String coverUrl = baseUrl + "/opds/covers/" + w.getId();
                sb.append("    <link rel=\"http://opds-spec.org/image\" href=\"").append(esc(coverUrl)).append("\" type=\"image/jpeg\"/>\n");
                sb.append("    <link rel=\"http://opds-spec.org/image/thumbnail\" href=\"").append(esc(coverUrl)).append("\" type=\"image/jpeg\"/>\n");
            }
            for (MediaFilesRecord mf : filesByWork.getOrDefault(w.getId(), List.of())) {
                String dlUrl = baseUrl + "/opds/download/" + mf.getId();
                sb.append("    <link rel=\"http://opds-spec.org/acquisition\" href=\"").append(esc(dlUrl))
                        .append("\" type=\"").append(esc(mimeForFormat(mf.getFileType())))
                        .append("\" length=\"").append(mf.getSizeBytes()).append("\"/>\n");
            }
            sb.append("  </entry>\n");
        }
        sb.append("</feed>\n");
        return sb.toString();
    }

    public static String mimeForFormat(String fileType) {
        if (fileType == null) return "application/octet-stream";
        return switch (fileType.toUpperCase(Locale.ROOT)) {
            case "EPUB", "KEPUB" -> "application/epub+zip";
            case "PDF" -> "application/pdf";
            case "CBZ" -> "application/vnd.comicbook+zip";
            case "CBR" -> "application/vnd.comicbook-rar";
            case "CB7" -> "application/x-7z-compressed";
            case "MOBI", "AZW3" -> "application/x-mobipocket-ebook";
            case "FB2" -> "application/x-fictionbook+xml";
            case "M4B", "M4A" -> "audio/mp4";
            case "MP3" -> "audio/mpeg";
            default -> "application/octet-stream";
        };
    }

    private static String resolveEffectiveSort(String explicit, ProtocolCredentialsRecord cred) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim().toLowerCase(Locale.ROOT);
        if (cred != null && cred.getOpdsSortOrder() != null && !cred.getOpdsSortOrder().isBlank()) {
            return cred.getOpdsSortOrder().toLowerCase(Locale.ROOT);
        }
        return "added_desc";
    }

    private static Map<String, NavItem> buildMenuCatalog() {
        Map<String, NavItem> m = new LinkedHashMap<>();
        m.put("recent", new NavItem("urn:yolk:opds:recent", "Recent Additions", "Latest books added to your library", "/opds/recent", true));
        m.put("popular", new NavItem("urn:yolk:opds:popular", "Popular / In Progress", "Most read books", "/opds/popular", true));
        m.put("top_rated", new NavItem("urn:yolk:opds:top-rated", "Top Rated", "Highest rated books", "/opds/top-rated", true));
        m.put("random", new NavItem("urn:yolk:opds:random", "Random Selection", "Discover random titles", "/opds/random", true));
        m.put("libraries", new NavItem("urn:yolk:opds:libraries", "Libraries", "Browse by library", "/opds/libraries", false));
        m.put("authors", new NavItem("urn:yolk:opds:authors", "Authors", "Browse by author", "/opds/authors", false));
        m.put("series", new NavItem("urn:yolk:opds:series", "Series", "Browse by series", "/opds/series", false));
        m.put("genres", new NavItem("urn:yolk:opds:genres", "Genres", "Browse by genre / category", "/opds/genres", false));
        m.put("tags", new NavItem("urn:yolk:opds:tags", "Tags", "Browse by tag", "/opds/tags", false));
        m.put("languages", new NavItem("urn:yolk:opds:languages", "Languages", "Browse by language", "/opds/languages", false));
        m.put("formats", new NavItem("urn:yolk:opds:formats", "Formats", "Browse by file format", "/opds/formats", false));
        m.put("shelves", new NavItem("urn:yolk:opds:shelves", "Shelves", "Browse your shelves", "/opds/shelves", false));
        m.put("magic_shelves", new NavItem("urn:yolk:opds:magic-shelves", "Magic Shelves", "Browse dynamic smart shelves", "/opds/magic-shelves", false));
        return m;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
