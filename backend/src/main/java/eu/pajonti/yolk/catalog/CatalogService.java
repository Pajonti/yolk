package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.jooq.tables.ComicMetadata;
import eu.pajonti.yolk.jooq.tables.ContributorAliases;
import eu.pajonti.yolk.jooq.tables.ContributorIdentifiers;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.Editions;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MagicShelfCache;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.SearchEvents;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.Shelves;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.ComicMetadataRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.UserWorkProgressRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.CursorPage;
import eu.pajonti.yolk.shared.HtmlSanitizerService;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SortField;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Unified catalog query, search (FTS5), facets, keyset pagination, work detail, inline/bulk edit,
 * series/contributors views and streaming ZIP export.
 */
@Service
public class CatalogService {

    public record WorkCardView(
            String id,
            String libraryId,
            String mediaMode,
            boolean isPhysical,
            String title,
            String sortTitle,
            String subtitle,
            List<String> authors,
            String seriesId,
            String seriesName,
            String seriesPosition,
            Integer publishedYear,
            String language,
            Integer pageCount,
            String primaryFormat,
            String primaryFileId,
            String bookCoverHash,
            String audioCoverHash,
            String readStatus,
            double progressPercent,
            Double personalRating,
            boolean isMissing,
            String addedAt
    ) {}

    public record MediaFileView(
            String id,
            String slot,
            String role,
            boolean folderBased,
            String fileType,
            String extension,
            boolean fixedLayout,
            String fileName,
            long sizeBytes,
            Double durationSeconds,
            int chapterCount,
            boolean missing
    ) {}

    public record EditionView(
            String id,
            String provider,
            String title,
            String isbn10,
            String isbn13,
            String asin,
            String publisher,
            String publishDate,
            Integer pageCount,
            String language,
            String format,
            String narrator,
            Double durationSeconds,
            boolean primary
    ) {}

    public record ContributorLinkView(String id, String name, String kind, String role) {}
    public record SeriesLinkView(String id, String title, String positionStr, Double positionNum) {}
    public record IdentifierView(String providerType, String externalId, Double rating, Integer reviewCount) {}
    public record ComicMetadataView(
            String issueNumber, String volumeName, Integer volumeNumber, String storyArc, String storyArcNumber,
            String imprint, String comicFormat, boolean blackAndWhite, boolean manga, String readingDirection,
            String webLink, String notes
    ) {}

    public record WorkDetailView(
            WorkCardView card,
            String description,
            String publisher,
            String publishedDate,
            Integer ageRating,
            String contentRating,
            boolean explicit,
            boolean abridged,
            Double durationSeconds,
            double metadataMatchScore,
            List<String> lockedFields,
            List<EditionView> editions,
            List<MediaFileView> files,
            List<IdentifierView> identifiers,
            List<ContributorLinkView> contributors,
            List<SeriesLinkView> series,
            List<String> categories,
            List<String> tags,
            List<String> moods,
            List<String> comicCharacters,
            List<String> comicTeams,
            List<String> comicLocations,
            ComicMetadataView comicMetadata,
            List<String> shelfIds,
            long notebookCount
    ) {}

    public record FacetBucket(String value, long count) {}
    public record CatalogFacets(
            List<FacetBucket> languages,
            List<FacetBucket> formats,
            List<FacetBucket> mediaModes,
            List<FacetBucket> readStatuses,
            List<FacetBucket> categories,
            List<FacetBucket> tags,
            Map<String, Long> missingCounts
    ) {}

    public record CatalogFilter(
            String query,
            String libraryId,
            String mediaMode,
            String format,
            String language,
            String category,
            String excludeCategory,
            String tag,
            String excludeTag,
            String mood,
            String authorId,
            String seriesId,
            String readStatus,
            Boolean unshelved,
            Boolean missingOnly,
            String missingField,
            String sortBy,
            String sortDir,
            String randomSeed,
            String cursor,
            int limit
    ) {}

    public record UpdateWorkInput(
            String title,
            String subtitle,
            String description,
            String publisher,
            String publishedDate,
            Integer publishedYear,
            String language,
            Integer pageCount,
            Integer ageRating,
            Boolean explicit,
            List<String> authors,
            List<String> narrators,
            String seriesName,
            String seriesPosition,
            List<String> categories,
            List<String> tags,
            List<String> moods,
            List<String> lockedFields
    ) {}

    public record BulkWorksRequest(
            List<String> workIds,
            String action,
            String mergeMode,
            UpdateWorkInput metadata,
            String readStatus,
            String shelfId,
            List<String> fields,
            boolean deleteDisk
    ) {}

    public record SeriesSummaryView(String id, String title, long bookCount, List<String> sampleWorkIds) {}
    public record ContributorSummaryView(String id, String name, String sortName, String kind, long bookCount) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final CatalogSecurityScope securityScope;
    private final WorkUpsertService workUpsertService;
    private final CoverStorageService coverStorage;
    private final HtmlSanitizerService htmlSanitizer;
    private final ObjectMapper objectMapper;

    public CatalogService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            CatalogSecurityScope securityScope,
            WorkUpsertService workUpsertService,
            CoverStorageService coverStorage,
            HtmlSanitizerService htmlSanitizer,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.securityScope = securityScope;
        this.workUpsertService = workUpsertService;
        this.coverStorage = coverStorage;
        this.htmlSanitizer = htmlSanitizer;
        this.objectMapper = objectMapper;
    }

    public CursorPage<WorkCardView> queryWorks(YolkPrincipal principal, CatalogFilter filter) {
        int limit = Math.clamp(filter.limit() <= 0 ? 40 : filter.limit(), 1, 200);
        Condition cond = buildFilterCondition(principal, filter);

        Long total = readDsl.selectCount().from(Works.WORKS).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;

        if (filter.query() != null && !filter.query().isBlank() && (filter.cursor() == null || filter.cursor().isBlank())) {
            recordSearchEventQuietly(principal, filter.query(), totalCount, "WEB");
        }

        String sortBy = filter.sortBy() == null ? "added_at" : filter.sortBy().toLowerCase(Locale.ROOT);
        boolean desc = !"asc".equalsIgnoreCase(filter.sortDir());

        // Keyset cursor support on primary sorts + deterministic random pagination
        if ("random".equals(sortBy)) {
            int offset = 0;
            if (filter.cursor() != null && !filter.cursor().isBlank()) {
                try {
                    offset = Integer.parseInt(CursorPage.decodeCursor(filter.cursor()));
                } catch (Exception ignored) {
                    offset = 0;
                }
            }
            long seed = (filter.randomSeed() != null && !filter.randomSeed().isBlank())
                    ? filter.randomSeed().hashCode()
                    : 42L;
            List<WorksRecord> all = readDsl.selectFrom(Works.WORKS).where(cond).fetch();
            all.sort(Comparator.comparingLong(w -> deterministicHash(w.getId(), seed)));
            int end = Math.min(all.size(), offset + limit);
            List<WorksRecord> slice = offset < all.size() ? all.subList(offset, end) : List.of();
            boolean hasMore = end < all.size();
            String nextCursor = hasMore ? CursorPage.encodeCursor(String.valueOf(end)) : null;
            return new CursorPage<>(toCardViews(slice, principal.userId()), nextCursor, hasMore, totalCount);
        }

        Condition pagedCond = applyKeysetCursor(cond, sortBy, desc, filter.cursor());
        List<SortField<?>> orderBy = resolveSort(sortBy, desc);

        List<WorksRecord> rows = readDsl.selectFrom(Works.WORKS)
                .where(pagedCond)
                .orderBy(orderBy)
                .limit(limit + 1)
                .fetch();

        boolean hasMore = rows.size() > limit;
        List<WorksRecord> pageRows = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = hasMore ? buildNextCursor(pageRows.getLast(), sortBy) : null;

        return new CursorPage<>(toCardViews(pageRows, principal.userId()), nextCursor, hasMore, totalCount);
    }

    public CatalogFacets computeFacets(YolkPrincipal principal, String libraryId) {
        Condition base = securityScope.visibleWorksCondition(principal);
        if (libraryId != null && !libraryId.isBlank()) {
            base = base.and(Works.WORKS.LIBRARY_ID.eq(libraryId));
        }

        List<FacetBucket> languages = readDsl.select(Works.WORKS.LANGUAGE, DSL.count())
                .from(Works.WORKS)
                .where(base.and(Works.WORKS.LANGUAGE.isNotNull()).and(Works.WORKS.LANGUAGE.ne("")))
                .groupBy(Works.WORKS.LANGUAGE)
                .orderBy(DSL.count().desc())
                .limit(30)
                .fetch(r -> new FacetBucket(r.value1(), r.value2()));

        List<FacetBucket> mediaModes = readDsl.select(Works.WORKS.MEDIA_MODE, DSL.count())
                .from(Works.WORKS)
                .where(base)
                .groupBy(Works.WORKS.MEDIA_MODE)
                .orderBy(DSL.count().desc())
                .fetch(r -> new FacetBucket(r.value1(), r.value2()));

        List<FacetBucket> formats = readDsl.select(MediaFiles.MEDIA_FILES.FILE_TYPE, DSL.countDistinct(MediaFiles.MEDIA_FILES.WORK_ID))
                .from(MediaFiles.MEDIA_FILES)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(MediaFiles.MEDIA_FILES.WORK_ID))
                .where(base.and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .groupBy(MediaFiles.MEDIA_FILES.FILE_TYPE)
                .orderBy(DSL.countDistinct(MediaFiles.MEDIA_FILES.WORK_ID).desc())
                .fetch(r -> new FacetBucket(r.value1(), r.value2()));

        List<FacetBucket> statuses = readDsl.select(DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNSET"), DSL.count())
                .from(Works.WORKS)
                .leftJoin(UserWorkProgress.USER_WORK_PROGRESS)
                .on(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId())))
                .where(base)
                .groupBy(DSL.coalesce(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNSET"))
                .orderBy(DSL.count().desc())
                .fetch(r -> new FacetBucket(r.value1(), r.value2()));

        List<FacetBucket> categories = taxonomyFacets(base, "CATEGORY");
        List<FacetBucket> tags = taxonomyFacets(base, "TAG");

        Map<String, Long> missing = new LinkedHashMap<>();
        missing.put("cover", countMatching(base.and(Works.WORKS.BOOK_COVER_PATH.isNull()).and(Works.WORKS.AUDIO_COVER_PATH.isNull())));
        missing.put("description", countMatching(base.and(Works.WORKS.DESCRIPTION.isNull().or(Works.WORKS.DESCRIPTION.eq("")))));
        missing.put("isbn", countMatching(base.and(DSL.notExists(
                DSL.selectOne().from(WorkIdentifiers.WORK_IDENTIFIERS)
                        .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(Works.WORKS.ID)
                                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("isbn13", "isbn10")))
        ))));
        missing.put("series", countMatching(base.and(DSL.notExists(
                DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
        ))));
        missing.put("year", countMatching(base.and(Works.WORKS.PUBLISHED_YEAR.isNull())));
        missing.put("author", countMatching(base.and(Works.WORKS.FTS_AUTHORS_TEXT.eq(""))));

        return new CatalogFacets(languages, formats, mediaModes, statuses, categories, tags, missing);
    }

    public Map<String, Object> unifiedCommandSearch(YolkPrincipal principal, String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of("works", List.of(), "series", List.of(), "contributors", List.of(), "shelves", List.of());
        }
        String fts = toFtsQuery(rawQuery);
        Condition visible = securityScope.visibleWorksCondition(principal);
        List<WorksRecord> workRows = fts.isEmpty() ? List.of() : readDsl.selectFrom(Works.WORKS)
                .where(visible.and(Works.WORKS.ID.in(
                        readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ? LIMIT 12", fts).getValues(0, String.class)
                )))
                .limit(12)
                .fetch();

        String like = "%" + TextNormalizer.foldForSearch(rawQuery) + "%";
        List<SeriesSummaryView> seriesRows = readDsl.selectFrom(Series.SERIES)
                .where(Series.SERIES.NORMALIZED_TITLE.like(like))
                .limit(8)
                .fetch(r -> new SeriesSummaryView(r.getId(), r.getTitle(), 0, List.of()));

        List<ContributorSummaryView> peopleRows = readDsl.selectFrom(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.like(like))
                .limit(8)
                .fetch(r -> new ContributorSummaryView(r.getId(), r.getName(), r.getSortName(), r.getKind(), 0));

        List<Map<String, String>> shelves = readDsl.select(Shelves.SHELVES.ID, Shelves.SHELVES.NAME)
                .from(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .and(DSL.lower(Shelves.SHELVES.NAME).like("%" + rawQuery.trim().toLowerCase(Locale.ROOT) + "%"))
                .limit(6)
                .fetch(r -> Map.of("id", r.value1(), "name", r.value2()));

        return Map.of(
                "works", toCardViews(workRows, principal.userId()),
                "series", seriesRows,
                "contributors", peopleRows,
                "shelves", shelves
        );
    }

    public WorkDetailView getWorkDetail(YolkPrincipal principal, String workId) {
        return getWorkDetailOn(readDsl, principal, workId);
    }

    private WorkDetailView getWorkDetailOn(DSLContext dsl, YolkPrincipal principal, String workId) {
        WorksRecord w = dsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal)))
                .fetchOne();
        if (w == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        WorkCardView card = toCardViewsOn(dsl, List.of(w), principal.userId()).getFirst();

        List<EditionView> editions = dsl.selectFrom(Editions.EDITIONS)
                .where(Editions.EDITIONS.WORK_ID.eq(workId))
                .orderBy(Editions.EDITIONS.IS_PRIMARY.desc())
                .fetch(e -> new EditionView(
                        e.getId(), e.getProvider(), e.getTitle(), e.getIsbn10(), e.getIsbn13(), e.getAsin(),
                        e.getPublisher(), e.getPublishDate(), e.getPageCount(), e.getLanguage(), e.getFormat(),
                        e.getNarrator(), e.getDurationSeconds(), e.getIsPrimary() == 1
                ));

        List<MediaFileView> files = dsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .fetch(f -> new MediaFileView(
                        f.getId(), f.getSlot(), f.getRole(), f.getIsFolderBased() == 1, f.getFileType(),
                        f.getExtension(), f.getIsFixedLayout() == 1, f.getFileName(), f.getSizeBytes(),
                        f.getDurationSeconds(), f.getChapterCount(), f.getIsMissing() == 1
                ));

        List<IdentifierView> identifiers = dsl.selectFrom(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .fetch(i -> new IdentifierView(i.getProviderType(), i.getExternalId(), i.getRating(), i.getReviewCount()));

        List<ContributorLinkView> contributors = dsl.select(
                        Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.KIND, WorkContributors.WORK_CONTRIBUTORS.ROLE)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetch(r -> new ContributorLinkView(r.value1(), r.value2(), r.value3(), r.value4()));

        List<SeriesLinkView> series = dsl.select(
                        Series.SERIES.ID, Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_STR, WorkSeries.WORK_SERIES.POSITION_NUM)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .fetch(r -> new SeriesLinkView(r.value1(), r.value2(), r.value3(), r.value4()));

        Map<String, List<String>> taxByKind = new HashMap<>();
        dsl.select(Taxonomies.TAXONOMIES.KIND, Taxonomies.TAXONOMIES.NAME)
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(workId))
                .fetch()
                .forEach(r -> taxByKind.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r.value2()));

        ComicMetadataRecord cm = dsl.selectFrom(ComicMetadata.COMIC_METADATA)
                .where(ComicMetadata.COMIC_METADATA.WORK_ID.eq(workId))
                .fetchOne();
        ComicMetadataView cmView = cm == null ? null : new ComicMetadataView(
                cm.getIssueNumber(), cm.getVolumeName(), cm.getVolumeNumber(), cm.getStoryArc(), cm.getStoryArcNumber(),
                cm.getImprint(), cm.getComicFormat(), cm.getBlackAndWhite() == 1, cm.getIsManga() == 1,
                cm.getReadingDirection(), cm.getWebLink(), cm.getNotes()
        );

        List<String> shelfIds = dsl.select(ShelfItems.SHELF_ITEMS.SHELF_ID)
                .from(ShelfItems.SHELF_ITEMS)
                .join(Shelves.SHELVES).on(Shelves.SHELVES.ID.eq(ShelfItems.SHELF_ITEMS.SHELF_ID))
                .where(ShelfItems.SHELF_ITEMS.WORK_ID.eq(workId)
                        .and(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1))))
                .fetchInto(String.class);

        Long nbCount = dsl.selectCount().from(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(workId)
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId())))
                .fetchOne(0, Long.class);

        return new WorkDetailView(
                card, w.getDescription(), w.getPublisher(), w.getPublishedDate(), w.getAgeRating(),
                w.getContentRating(), w.getExplicit() == 1, w.getAbridged() == 1, w.getDurationSeconds(),
                w.getMetadataMatchScore(), readStringList(w.getLockedFieldsJson()),
                editions, files, identifiers, contributors, series,
                taxByKind.getOrDefault("CATEGORY", List.of()),
                taxByKind.getOrDefault("TAG", List.of()),
                taxByKind.getOrDefault("MOOD", List.of()),
                taxByKind.getOrDefault("COMIC_CHARACTER", List.of()),
                taxByKind.getOrDefault("COMIC_TEAM", List.of()),
                taxByKind.getOrDefault("COMIC_LOCATION", List.of()),
                cmView, shelfIds, nbCount == null ? 0L : nbCount
        );
    }

    @Transactional
    public WorkDetailView updateWork(YolkPrincipal principal, String workId, UpdateWorkInput input) {
        WorksRecord existing = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        String now = Instant.now().toString();
        var upd = writeDsl.update(Works.WORKS).set(Works.WORKS.UPDATED_AT, now);
        if (input.title() != null && !input.title().isBlank()) {
            String t = TextNormalizer.toCanonicalNfc(input.title());
            upd = upd.set(Works.WORKS.TITLE, t).set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(t));
        }
        if (input.subtitle() != null) upd = upd.set(Works.WORKS.SUBTITLE, input.subtitle());
        if (input.description() != null) upd = upd.set(Works.WORKS.DESCRIPTION, htmlSanitizer.sanitizeDescription(input.description()));
        if (input.publisher() != null) upd = upd.set(Works.WORKS.PUBLISHER, input.publisher());
        if (input.publishedDate() != null) upd = upd.set(Works.WORKS.PUBLISHED_DATE, input.publishedDate());
        if (input.publishedYear() != null) upd = upd.set(Works.WORKS.PUBLISHED_YEAR, input.publishedYear());
        if (input.language() != null) upd = upd.set(Works.WORKS.LANGUAGE, input.language());
        if (input.pageCount() != null) upd = upd.set(Works.WORKS.PAGE_COUNT, input.pageCount());
        if (input.ageRating() != null) upd = upd.set(Works.WORKS.AGE_RATING, input.ageRating());
        if (input.explicit() != null) upd = upd.set(Works.WORKS.EXPLICIT, input.explicit() ? 1 : 0);
        if (input.lockedFields() != null) upd = upd.set(Works.WORKS.LOCKED_FIELDS_JSON, writeJson(input.lockedFields()));
        upd.where(Works.WORKS.ID.eq(workId)).execute();

        if (input.authors() != null) {
            writeDsl.deleteFrom(WorkContributors.WORK_CONTRIBUTORS)
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId)
                            .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                    .execute();
            int ord = 0;
            for (String a : input.authors()) {
                workUpsertService.linkContributorOn(writeDsl, workId, a, "AUTHOR", "AUTHOR", ord++, now);
            }
        }
        if (input.narrators() != null) {
            writeDsl.deleteFrom(WorkContributors.WORK_CONTRIBUTORS)
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId)
                            .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("NARRATOR")))
                    .execute();
            int ord = 0;
            for (String n : input.narrators()) {
                workUpsertService.linkContributorOn(writeDsl, workId, n, "NARRATOR", "NARRATOR", ord++, now);
            }
        }
        if (input.seriesName() != null) {
            writeDsl.deleteFrom(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId)).execute();
            if (!input.seriesName().isBlank()) {
                Double posNum = null;
                if (input.seriesPosition() != null && !input.seriesPosition().isBlank()) {
                    try {
                        posNum = Double.parseDouble(input.seriesPosition().replace(',', '.'));
                    } catch (NumberFormatException ignored) {
                        // keep null
                    }
                }
                workUpsertService.linkSeriesOn(writeDsl, workId, input.seriesName(), input.seriesPosition(), posNum, "MANUAL", now);
            }
        }
        replaceTaxonomiesOn(writeDsl, workId, "CATEGORY", input.categories(), now);
        replaceTaxonomiesOn(writeDsl, workId, "TAG", input.tags(), now);
        replaceTaxonomiesOn(writeDsl, workId, "MOOD", input.moods(), now);

        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, workId);
        invalidateMagicShelfCachesOn(writeDsl);
        return getWorkDetailOn(writeDsl, principal, workId);
    }

    @Transactional
    public void deleteWork(String workId, boolean hard, boolean deleteDisk) {
        WorksRecord w = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (w == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        if (deleteDisk) {
            List<MediaFilesRecord> files = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                    .fetch();
            LibraryRootsRecord root = w.getLibraryRootId() == null ? null : writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                    .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(w.getLibraryRootId())).fetchOne();
            if (root != null) {
                Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
                for (MediaFilesRecord mf : files) {
                    Path target = rootPath.resolve(mf.getRelPath()).normalize();
                    if (target.startsWith(rootPath) && Files.isRegularFile(target)) {
                        try {
                            Files.deleteIfExists(target);
                        } catch (IOException ignored) {
                            // Best effort
                        }
                    }
                }
            }
        }
        if (hard) {
            coverStorage.deleteWorkCovers(workId);
            writeDsl.deleteFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).execute();
        } else {
            String now = Instant.now().toString();
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.DELETED_AT, now)
                    .set(Works.WORKS.UPDATED_AT, now)
                    .where(Works.WORKS.ID.eq(workId))
                    .execute();
        }
        invalidateMagicShelfCachesOn(writeDsl);
    }

    @Transactional
    public Map<String, Object> executeBulk(YolkPrincipal principal, BulkWorksRequest req) {
        if (req.workIds() == null || req.workIds().isEmpty()) {
            return Map.of("affected", 0);
        }
        String action = req.action() == null ? "" : req.action().toUpperCase(Locale.ROOT);
        int affected = 0;
        String now = Instant.now().toString();

        for (String id : req.workIds()) {
            switch (action) {
                case "SET_STATUS" -> {
                    if (req.readStatus() != null) {
                        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, id)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, req.readStatus().toUpperCase())
                                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, now)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                                .doUpdate()
                                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, req.readStatus().toUpperCase())
                                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, now)
                                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                                .execute();
                        affected++;
                    }
                }
                case "ADD_TO_SHELF" -> {
                    if (req.shelfId() != null) {
                        writeDsl.insertInto(ShelfItems.SHELF_ITEMS)
                                .set(ShelfItems.SHELF_ITEMS.SHELF_ID, req.shelfId())
                                .set(ShelfItems.SHELF_ITEMS.WORK_ID, id)
                                .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, 0)
                                .set(ShelfItems.SHELF_ITEMS.ADDED_AT, now)
                                .onConflictDoNothing()
                                .execute();
                        affected++;
                    }
                }
                case "REMOVE_FROM_SHELF" -> {
                    if (req.shelfId() != null) {
                        affected += writeDsl.deleteFrom(ShelfItems.SHELF_ITEMS)
                                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(req.shelfId()).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(id)))
                                .execute();
                    }
                }
                case "SWAP_AUTHOR_TITLE" -> {
                    WorksRecord w = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(id)).fetchOne();
                    if (w != null && w.getFtsAuthorsText() != null && !w.getFtsAuthorsText().isBlank()) {
                        String oldTitle = w.getTitle();
                        String oldAuthor = w.getFtsAuthorsText();
                        updateWork(principal, id, new UpdateWorkInput(
                                oldAuthor, null, null, null, null, null, null, null, null, null,
                                List.of(oldTitle), null, null, null, null, null, null, null
                        ));
                        affected++;
                    }
                }
                case "LOCK_FIELDS", "UNLOCK_FIELDS" -> {
                    WorksRecord w = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(id)).fetchOne();
                    if (w != null && req.fields() != null) {
                        Set<String> locks = new LinkedHashSet<>(readStringList(w.getLockedFieldsJson()));
                        if ("LOCK_FIELDS".equals(action)) locks.addAll(req.fields());
                        else locks.removeAll(req.fields());
                        writeDsl.update(Works.WORKS)
                                .set(Works.WORKS.LOCKED_FIELDS_JSON, writeJson(new ArrayList<>(locks)))
                                .set(Works.WORKS.UPDATED_AT, now)
                                .where(Works.WORKS.ID.eq(id))
                                .execute();
                        affected++;
                    }
                }
                case "EDIT_METADATA" -> {
                    if (req.metadata() != null) {
                        updateWork(principal, id, req.metadata());
                        affected++;
                    }
                }
                case "DELETE_SOFT" -> {
                    deleteWork(id, false, false);
                    affected++;
                }
                case "DELETE_HARD" -> {
                    deleteWork(id, true, req.deleteDisk());
                    affected++;
                }
                default -> throw new IllegalArgumentException("Unsupported bulk action: " + action);
            }
        }
        invalidateMagicShelfCachesOn(writeDsl);
        return Map.of("action", action, "affected", affected);
    }

    /**
     * Streams up to 40 works' primary files into an uncompressed ZIP (STORED) without temp files.
     */
    public void streamBulkZip(YolkPrincipal principal, List<String> workIds, OutputStream out) throws IOException {
        if (workIds == null || workIds.isEmpty() || workIds.size() > 40) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Between 1 and 40 works can be downloaded as ZIP");
        }
        Condition visible = securityScope.visibleWorksCondition(principal);
        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.in(workIds).and(visible))
                .fetch();

        Set<String> usedNames = new LinkedHashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.setMethod(ZipOutputStream.STORED);
            for (WorksRecord w : works) {
                if (w.getLibraryRootId() == null) continue;
                LibraryRootsRecord root = readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                        .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(w.getLibraryRootId())).fetchOne();
                MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                        .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc())
                        .limit(1)
                        .fetchOne();
                if (root == null || mf == null) continue;
                Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
                Path file = rootPath.resolve(mf.getRelPath()).normalize();
                if (!file.startsWith(rootPath) || !Files.isRegularFile(file)) continue;

                byte[] bytes = Files.readAllBytes(file);
                String entryName = mf.getFileName();
                int dup = 1;
                while (!usedNames.add(entryName)) {
                    entryName = (dup++) + "_" + mf.getFileName();
                }
                CRC32 crc = new CRC32();
                crc.update(bytes);
                ZipEntry entry = new ZipEntry(entryName);
                entry.setSize(bytes.length);
                entry.setCompressedSize(bytes.length);
                entry.setCrc(crc.getValue());
                zos.putNextEntry(entry);
                zos.write(bytes);
                zos.closeEntry();
            }
        }
    }

    public List<SeriesSummaryView> listSeries(YolkPrincipal principal) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        var rows = readDsl.select(Series.SERIES.ID, Series.SERIES.TITLE, Works.WORKS.ID)
                .from(Series.SERIES)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .where(visible)
                .orderBy(Series.SERIES.SORT_TITLE.asc(), WorkSeries.WORK_SERIES.POSITION_NUM.asc())
                .fetch();

        Map<String, String> titles = new LinkedHashMap<>();
        Map<String, List<String>> workIdsBySeries = new LinkedHashMap<>();
        for (var r : rows) {
            titles.putIfAbsent(r.value1(), r.value2());
            workIdsBySeries.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r.value3());
        }
        return titles.entrySet().stream()
                .map(e -> {
                    List<String> ids = workIdsBySeries.getOrDefault(e.getKey(), List.of());
                    return new SeriesSummaryView(e.getKey(), e.getValue(), ids.size(), ids.stream().limit(4).toList());
                })
                .toList();
    }

    public Map<String, Object> getSeriesDetail(YolkPrincipal principal, String seriesId) {
        var series = readDsl.selectFrom(Series.SERIES).where(Series.SERIES.ID.eq(seriesId)).fetchOne();
        if (series == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Series not found");
        }
        Condition visible = securityScope.visibleWorksCondition(principal);
        List<WorksRecord> works = readDsl.select(Works.WORKS.fields())
                .from(Works.WORKS)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId).and(visible))
                .orderBy(WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast(), Works.WORKS.SORT_TITLE.asc())
                .fetchInto(WorksRecord.class);
        return Map.of(
                "id", series.getId(),
                "title", series.getTitle(),
                "description", series.getDescription() == null ? "" : series.getDescription(),
                "works", toCardViews(works, principal.userId())
        );
    }

    public List<ContributorSummaryView> listContributors(YolkPrincipal principal, String kind) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        Condition cond = visible;
        if (kind != null && !kind.isBlank()) {
            cond = cond.and(Contributors.CONTRIBUTORS.KIND.eq(kind.toUpperCase()));
        }
        return readDsl.select(
                        Contributors.CONTRIBUTORS.ID,
                        Contributors.CONTRIBUTORS.NAME,
                        Contributors.CONTRIBUTORS.SORT_NAME,
                        Contributors.CONTRIBUTORS.KIND,
                        DSL.countDistinct(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                .where(cond)
                .groupBy(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.SORT_NAME, Contributors.CONTRIBUTORS.KIND)
                .orderBy(Contributors.CONTRIBUTORS.SORT_NAME.asc())
                .fetch(r -> new ContributorSummaryView(r.value1(), r.value2(), r.value3(), r.value4(), r.value5()));
    }

    public Map<String, Object> getContributorDetail(YolkPrincipal principal, String contributorId) {
        var c = readDsl.selectFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(contributorId)).fetchOne();
        if (c == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Contributor not found");
        }
        Condition visible = securityScope.visibleWorksCondition(principal);
        List<WorksRecord> works = readDsl.selectDistinct(Works.WORKS.fields())
                .from(Works.WORKS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(Works.WORKS.ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(contributorId).and(visible))
                .orderBy(Works.WORKS.SORT_TITLE.asc())
                .fetchInto(WorksRecord.class);
        List<String> aliases = readDsl.select(ContributorAliases.CONTRIBUTOR_ALIASES.ALIAS_NAME)
                .from(ContributorAliases.CONTRIBUTOR_ALIASES)
                .where(ContributorAliases.CONTRIBUTOR_ALIASES.CONTRIBUTOR_ID.eq(contributorId))
                .fetchInto(String.class);
        List<Map<String, String>> ids = readDsl.select(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.PROVIDER_TYPE, ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.EXTERNAL_ID)
                .from(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS)
                .where(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.CONTRIBUTOR_ID.eq(contributorId))
                .fetch(r -> Map.of("provider", r.value1(), "externalId", r.value2()));

        return Map.of(
                "id", c.getId(),
                "name", c.getName(),
                "sortName", c.getSortName(),
                "kind", c.getKind(),
                "description", c.getDescription() == null ? "" : c.getDescription(),
                "aliases", aliases,
                "identifiers", ids,
                "works", toCardViews(works, principal.userId())
        );
    }

    public List<WorkCardView> toCardViews(List<WorksRecord> rows, String userId) {
        return toCardViewsOn(readDsl, rows, userId);
    }

    public List<WorkCardView> toCardViewsOn(DSLContext dsl, List<WorksRecord> rows, String userId) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<String> ids = rows.stream().map(WorksRecord::getId).toList();

        // Batch fetch authors, primary series, primary files, and user progress (zero N+1!)
        Map<String, List<String>> authorsByWork = new HashMap<>();
        dsl.select(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.in(ids).and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetch()
                .forEach(r -> authorsByWork.computeIfAbsent(r.value1(), k -> new ArrayList<>()).add(r.value2()));

        Map<String, SeriesLinkView> seriesByWork = new HashMap<>();
        dsl.select(WorkSeries.WORK_SERIES.WORK_ID, Series.SERIES.ID, Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_STR, WorkSeries.WORK_SERIES.POSITION_NUM)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.in(ids))
                .fetch()
                .forEach(r -> seriesByWork.putIfAbsent(r.value1(), new SeriesLinkView(r.value2(), r.value3(), r.value4(), r.value5())));

        Map<String, MediaFilesRecord> primaryFileByWork = new HashMap<>();
        dsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.in(ids).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .fetch()
                .forEach(f -> primaryFileByWork.putIfAbsent(f.getWorkId(), f));

        Map<String, UserWorkProgressRecord> progByWork = new HashMap<>();
        if (userId != null) {
            dsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                    .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(userId)
                            .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.in(ids)))
                    .fetch()
                    .forEach(p -> progByWork.put(p.getWorkId(), p));
        }

        List<WorkCardView> cards = new ArrayList<>(rows.size());
        for (WorksRecord w : rows) {
            SeriesLinkView s = seriesByWork.get(w.getId());
            MediaFilesRecord mf = primaryFileByWork.get(w.getId());
            UserWorkProgressRecord p = progByWork.get(w.getId());
            cards.add(new WorkCardView(
                    w.getId(),
                    w.getLibraryId(),
                    w.getMediaMode(),
                    w.getIsPhysical() == 1,
                    w.getTitle(),
                    w.getSortTitle(),
                    w.getSubtitle(),
                    authorsByWork.getOrDefault(w.getId(), List.of()),
                    s != null ? s.id() : null,
                    s != null ? s.title() : null,
                    s != null ? s.positionStr() : null,
                    w.getPublishedYear(),
                    w.getLanguage(),
                    w.getPageCount(),
                    mf != null ? mf.getFileType() : (w.getIsPhysical() == 1 ? "PHY" : null),
                    mf != null ? mf.getId() : null,
                    w.getBookCoverHash(),
                    w.getAudioCoverHash(),
                    p != null ? p.getReadStatus() : "UNSET",
                    p != null ? p.getProgressPercent() : 0.0,
                    p != null ? p.getPersonalRating() : null,
                    w.getIsMissing() == 1,
                    w.getAddedAt()
            ));
        }
        return cards;
    }

    public void invalidateMagicShelfCachesOn(DSLContext dsl) {
        dsl.deleteFrom(MagicShelfCache.MAGIC_SHELF_CACHE).execute();
    }

    private Condition buildFilterCondition(YolkPrincipal principal, CatalogFilter f) {
        Condition cond = securityScope.visibleWorksCondition(principal);

        if (f.query() != null && !f.query().isBlank()) {
            String fts = toFtsQuery(f.query());
            if (!fts.isEmpty()) {
                List<String> matchedIds = readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ?", fts)
                        .getValues(0, String.class);
                if (matchedIds.isEmpty()) {
                    return DSL.falseCondition();
                }
                cond = cond.and(Works.WORKS.ID.in(matchedIds));
            }
        }
        if (f.libraryId() != null && !f.libraryId().isBlank()) cond = cond.and(Works.WORKS.LIBRARY_ID.eq(f.libraryId()));
        if (f.mediaMode() != null && !f.mediaMode().isBlank()) cond = cond.and(Works.WORKS.MEDIA_MODE.eq(f.mediaMode().toUpperCase()));
        if (f.language() != null && !f.language().isBlank()) cond = cond.and(Works.WORKS.LANGUAGE.eq(f.language()));
        if (Boolean.TRUE.equals(f.missingOnly())) cond = cond.and(Works.WORKS.IS_MISSING.eq(1));

        if (f.format() != null && !f.format().isBlank()) {
            cond = cond.and(DSL.exists(
                    DSL.selectOne().from(MediaFiles.MEDIA_FILES)
                            .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID)
                                    .and(MediaFiles.MEDIA_FILES.FILE_TYPE.eq(f.format().toUpperCase()))
                                    .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
            ));
        }
        if (f.authorId() != null && !f.authorId().isBlank()) {
            cond = cond.and(DSL.exists(
                    DSL.selectOne().from(WorkContributors.WORK_CONTRIBUTORS)
                            .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(Works.WORKS.ID)
                                    .and(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(f.authorId())))
            ));
        }
        if (f.seriesId() != null && !f.seriesId().isBlank()) {
            cond = cond.and(DSL.exists(
                    DSL.selectOne().from(WorkSeries.WORK_SERIES)
                            .where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID)
                                    .and(WorkSeries.WORK_SERIES.SERIES_ID.eq(f.seriesId())))
            ));
        }
        if (f.category() != null && !f.category().isBlank()) {
            cond = cond.and(hasTaxonomy("CATEGORY", f.category()));
        }
        if (f.excludeCategory() != null && !f.excludeCategory().isBlank()) {
            cond = cond.and(DSL.not(hasTaxonomy("CATEGORY", f.excludeCategory())));
        }
        if (f.tag() != null && !f.tag().isBlank()) {
            cond = cond.and(hasTaxonomy("TAG", f.tag()));
        }
        if (f.excludeTag() != null && !f.excludeTag().isBlank()) {
            cond = cond.and(DSL.not(hasTaxonomy("TAG", f.excludeTag())));
        }
        if (f.mood() != null && !f.mood().isBlank()) {
            cond = cond.and(hasTaxonomy("MOOD", f.mood()));
        }
        if (f.readStatus() != null && !f.readStatus().isBlank()) {
            String st = f.readStatus().toUpperCase();
            if ("UNSET".equals(st)) {
                cond = cond.and(DSL.notExists(
                        DSL.selectOne().from(UserWorkProgress.USER_WORK_PROGRESS)
                                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.ne("UNSET")))
                ));
            } else {
                cond = cond.and(DSL.exists(
                        DSL.selectOne().from(UserWorkProgress.USER_WORK_PROGRESS)
                                .where(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(Works.WORKS.ID)
                                        .and(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                                        .and(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS.eq(st)))
                ));
            }
        }
        if (Boolean.TRUE.equals(f.unshelved())) {
            cond = cond.and(DSL.notExists(
                    DSL.selectOne().from(ShelfItems.SHELF_ITEMS)
                            .join(Shelves.SHELVES).on(Shelves.SHELVES.ID.eq(ShelfItems.SHELF_ITEMS.SHELF_ID))
                            .where(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID)
                                    .and(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1))))
            ));
        }
        if (f.missingField() != null && !f.missingField().isBlank()) {
            cond = cond.and(switch (f.missingField().toLowerCase(Locale.ROOT)) {
                case "cover" -> Works.WORKS.BOOK_COVER_PATH.isNull().and(Works.WORKS.AUDIO_COVER_PATH.isNull());
                case "description" -> Works.WORKS.DESCRIPTION.isNull().or(Works.WORKS.DESCRIPTION.eq(""));
                case "year" -> Works.WORKS.PUBLISHED_YEAR.isNull();
                case "author" -> Works.WORKS.FTS_AUTHORS_TEXT.eq("");
                case "series" -> DSL.notExists(DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID)));
                case "isbn" -> DSL.notExists(DSL.selectOne().from(WorkIdentifiers.WORK_IDENTIFIERS)
                        .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(Works.WORKS.ID)
                                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("isbn13", "isbn10"))));
                default -> DSL.trueCondition();
            });
        }
        return cond;
    }

    private Condition hasTaxonomy(String kind, String name) {
        String norm = TextNormalizer.foldForSearch(name);
        return DSL.exists(
                DSL.selectOne().from(WorkTaxonomies.WORK_TAXONOMIES)
                        .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                        .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(Works.WORKS.ID)
                                .and(Taxonomies.TAXONOMIES.KIND.eq(kind))
                                .and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.eq(norm)))
        );
    }

    private Condition applyKeysetCursor(Condition base, String sortBy, boolean desc, String cursor) {
        if (cursor == null || cursor.isBlank()) return base;
        String decoded = CursorPage.decodeCursor(cursor);
        int sep = decoded.lastIndexOf('|');
        if (sep <= 0) return base;
        String keyVal = decoded.substring(0, sep);
        String lastId = decoded.substring(sep + 1);

        return switch (sortBy) {
            case "title" -> desc
                    ? base.and(Works.WORKS.SORT_TITLE.lt(keyVal).or(Works.WORKS.SORT_TITLE.eq(keyVal).and(Works.WORKS.ID.lt(lastId))))
                    : base.and(Works.WORKS.SORT_TITLE.gt(keyVal).or(Works.WORKS.SORT_TITLE.eq(keyVal).and(Works.WORKS.ID.gt(lastId))));
            case "published_year" -> {
                int y = Integer.parseInt(keyVal);
                yield desc
                        ? base.and(Works.WORKS.PUBLISHED_YEAR.lt(y).or(Works.WORKS.PUBLISHED_YEAR.eq(y).and(Works.WORKS.ID.lt(lastId))))
                        : base.and(Works.WORKS.PUBLISHED_YEAR.gt(y).or(Works.WORKS.PUBLISHED_YEAR.eq(y).and(Works.WORKS.ID.gt(lastId))));
            }
            default -> desc
                    ? base.and(Works.WORKS.ADDED_AT.lt(keyVal).or(Works.WORKS.ADDED_AT.eq(keyVal).and(Works.WORKS.ID.lt(lastId))))
                    : base.and(Works.WORKS.ADDED_AT.gt(keyVal).or(Works.WORKS.ADDED_AT.eq(keyVal).and(Works.WORKS.ID.gt(lastId))));
        };
    }

    private List<SortField<?>> resolveSort(String sortBy, boolean desc) {
        return switch (sortBy) {
            case "title" -> desc
                    ? List.of(Works.WORKS.SORT_TITLE.desc(), Works.WORKS.ID.desc())
                    : List.of(Works.WORKS.SORT_TITLE.asc(), Works.WORKS.ID.asc());
            case "published_year" -> desc
                    ? List.of(Works.WORKS.PUBLISHED_YEAR.desc().nullsLast(), Works.WORKS.ID.desc())
                    : List.of(Works.WORKS.PUBLISHED_YEAR.asc().nullsLast(), Works.WORKS.ID.asc());
            default -> desc
                    ? List.of(Works.WORKS.ADDED_AT.desc(), Works.WORKS.ID.desc())
                    : List.of(Works.WORKS.ADDED_AT.asc(), Works.WORKS.ID.asc());
        };
    }

    private String buildNextCursor(WorksRecord last, String sortBy) {
        String key = switch (sortBy) {
            case "title" -> last.getSortTitle();
            case "published_year" -> String.valueOf(last.getPublishedYear() == null ? 0 : last.getPublishedYear());
            default -> last.getAddedAt();
        };
        return CursorPage.encodeCursor(key + "|" + last.getId());
    }

    private List<FacetBucket> taxonomyFacets(Condition base, String kind) {
        return readDsl.select(Taxonomies.TAXONOMIES.NAME, DSL.countDistinct(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID))
                .from(Taxonomies.TAXONOMIES)
                .join(WorkTaxonomies.WORK_TAXONOMIES).on(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(Taxonomies.TAXONOMIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID))
                .where(base.and(Taxonomies.TAXONOMIES.KIND.eq(kind)))
                .groupBy(Taxonomies.TAXONOMIES.NAME)
                .orderBy(DSL.countDistinct(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID).desc())
                .limit(30)
                .fetch(r -> new FacetBucket(r.value1(), r.value2()));
    }

    private long countMatching(Condition cond) {
        Long c = readDsl.selectCount().from(Works.WORKS).where(cond).fetchOne(0, Long.class);
        return c == null ? 0L : c;
    }

    private void replaceTaxonomiesOn(DSLContext dsl, String workId, String kind, List<String> values, String now) {
        if (values == null) return;
        dsl.deleteFrom(WorkTaxonomies.WORK_TAXONOMIES)
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(workId)
                        .and(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.in(
                                dsl.select(Taxonomies.TAXONOMIES.ID).from(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.KIND.eq(kind))
                        )))
                .execute();
        for (String v : values) {
            workUpsertService.linkTaxonomyOn(dsl, workId, kind, v, now);
        }
    }

    public static String toFtsQuery(String raw) {
        String folded = TextNormalizer.foldForSearch(raw);
        if (folded.isEmpty()) return "";
        String[] parts = folded.split(" ");
        List<String> terms = new ArrayList<>();
        for (String p : parts) {
            if (!p.isBlank()) terms.add("\"" + p + "\"*");
        }
        return String.join(" ", terms);
    }

    private void recordSearchEventQuietly(YolkPrincipal principal, String query, long resultCount, String channel) {
        try {
            String trimmed = query.trim();
            if (trimmed.length() < 2) return;
            if (trimmed.length() > 160) trimmed = trimmed.substring(0, 160);
            writeDsl.insertInto(SearchEvents.SEARCH_EVENTS)
                    .set(SearchEvents.SEARCH_EVENTS.ID, java.util.UUID.randomUUID().toString())
                    .set(SearchEvents.SEARCH_EVENTS.USER_ID, principal != null ? principal.userId() : null)
                    .set(SearchEvents.SEARCH_EVENTS.QUERY_TEXT, trimmed)
                    .set(SearchEvents.SEARCH_EVENTS.RESULT_COUNT, (int) Math.min(Integer.MAX_VALUE, resultCount))
                    .set(SearchEvents.SEARCH_EVENTS.CHANNEL, channel)
                    .set(SearchEvents.SEARCH_EVENTS.CREATED_AT, Instant.now().toString())
                    .execute();
        } catch (Exception ignored) {
            // Non-blocking telemetry
        }
    }

    private long deterministicHash(String id, long seed) {
        long h = seed ^ (id.hashCode() * 0x9E3779B97F4A7C15L);
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return h;
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
