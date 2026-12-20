package eu.pajonti.yolk.protocols.komga;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.*;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Komga REST API v1 compatibility service (REQ-12-04):
 * - Exposes Libraries, Series (including virtual group_unknown for standalone works), Books,
 *   Collections (standard Shelves + Magic Shelves), and Read Progress.
 * - Streams real pages for CBZ/CBX archives AND renders PDF pages via Apache PDFBox PDFRenderer (Apache-2.0)
 *   with disk caching under /config/cache/komga-pdf/.
 * - Supports Clean Mode (?clean=true) stripping verbose metadata clutter for minimalist readers.
 */
@Service
public class KomgaService {

    public static final String GROUP_UNKNOWN_ID = "group_unknown";
    private static final Set<String> IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "webp", "gif", "bmp");

    public record RenderedPage(byte[] bytes, String mediaType, String fileName) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final YolkProperties properties;
    private final CatalogSecurityScope securityScope;
    private final LibraryService libraryService;
    private final ReaderFileResolver fileResolver;
    private final MagicShelfService magicShelfService;

    public KomgaService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            YolkProperties properties,
            CatalogSecurityScope securityScope,
            LibraryService libraryService,
            ReaderFileResolver fileResolver,
            MagicShelfService magicShelfService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.properties = properties;
        this.securityScope = securityScope;
        this.libraryService = libraryService;
        this.fileResolver = fileResolver;
        this.magicShelfService = magicShelfService;
    }

    public List<Map<String, Object>> listLibraries(YolkPrincipal principal) {
        Set<String> ids = libraryService.resolveAccessibleLibraryIds(principal);
        if (ids.isEmpty()) return List.of();
        return readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.in(ids))
                .orderBy(Libraries.LIBRARIES.NAME.asc())
                .fetch(lib -> Map.<String, Object>of(
                        "id", lib.getId(),
                        "name", lib.getName(),
                        "root", "",
                        "unavailable", false
                ));
    }

    public Map<String, Object> listSeries(YolkPrincipal principal, String libraryId, String search, int page, int size, boolean clean) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        if (libraryId != null && !libraryId.isBlank()) {
            visible = visible.and(Works.WORKS.LIBRARY_ID.eq(libraryId));
        }

        List<Map<String, Object>> allSeries = new ArrayList<>();
        var realSeries = readDsl.select(
                        Series.SERIES.ID, Series.SERIES.TITLE, Series.SERIES.SORT_TITLE,
                        Series.SERIES.DESCRIPTION, Series.SERIES.CREATED_AT, Series.SERIES.UPDATED_AT,
                        DSL.min(Works.WORKS.LIBRARY_ID), DSL.countDistinct(Works.WORKS.ID))
                .from(Series.SERIES)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .where(visible)
                .groupBy(Series.SERIES.ID, Series.SERIES.TITLE, Series.SERIES.SORT_TITLE,
                        Series.SERIES.DESCRIPTION, Series.SERIES.CREATED_AT, Series.SERIES.UPDATED_AT)
                .orderBy(Series.SERIES.SORT_TITLE.asc())
                .fetch();

        String needle = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        for (var r : realSeries) {
            String title = r.value2();
            if (!needle.isEmpty() && !title.toLowerCase(Locale.ROOT).contains(needle)) continue;
            allSeries.add(buildSeriesDto(r.value1(), r.value7(), title, r.value3(), r.value4(), r.value8(), r.value5(), r.value6(), clean));
        }

        // Virtual group_unknown series for standalone works with no series assignment
        Condition ungrouped = visible.and(DSL.notExists(
                DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
        ));
        Long ungroupedCount = readDsl.selectCount().from(Works.WORKS).where(ungrouped).fetchOne(0, Long.class);
        if (ungroupedCount != null && ungroupedCount > 0 && (needle.isEmpty() || "ungrouped".contains(needle))) {
            String firstLib = readDsl.select(Works.WORKS.LIBRARY_ID).from(Works.WORKS).where(ungrouped).limit(1).fetchOneInto(String.class);
            String now = Instant.now().toString();
            allSeries.add(buildSeriesDto(GROUP_UNKNOWN_ID, firstLib != null ? firstLib : "default",
                    "Ungrouped Books", "Ungrouped Books", "Standalone books and comics without a series",
                    ungroupedCount.intValue(), now, now, clean));
        }

        return paginate(allSeries, page, size);
    }

    public Map<String, Object> getSeries(YolkPrincipal principal, String seriesId, boolean clean) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        if (GROUP_UNKNOWN_ID.equals(seriesId)) {
            Condition ungrouped = visible.and(DSL.notExists(
                    DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
            ));
            Long cnt = readDsl.selectCount().from(Works.WORKS).where(ungrouped).fetchOne(0, Long.class);
            String firstLib = readDsl.select(Works.WORKS.LIBRARY_ID).from(Works.WORKS).where(ungrouped).limit(1).fetchOneInto(String.class);
            String now = Instant.now().toString();
            return buildSeriesDto(GROUP_UNKNOWN_ID, firstLib != null ? firstLib : "default",
                    "Ungrouped Books", "Ungrouped Books", "Standalone books", cnt == null ? 0 : cnt.intValue(), now, now, clean);
        }
        SeriesRecord s = readDsl.selectFrom(Series.SERIES).where(Series.SERIES.ID.eq(seriesId)).fetchOne();
        if (s == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Series not found");
        Long cnt = readDsl.selectCount().from(Works.WORKS)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId).and(visible))
                .fetchOne(0, Long.class);
        String firstLib = readDsl.select(Works.WORKS.LIBRARY_ID).from(Works.WORKS)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId).and(visible))
                .limit(1).fetchOneInto(String.class);
        return buildSeriesDto(s.getId(), firstLib != null ? firstLib : "default", s.getTitle(), s.getSortTitle(),
                s.getDescription(), cnt == null ? 0 : cnt.intValue(), s.getCreatedAt(), s.getUpdatedAt(), clean);
    }

    public Map<String, Object> listSeriesBooks(YolkPrincipal principal, String seriesId, int page, int size, boolean clean) {
        Condition visible = securityScope.visibleWorksCondition(principal);
        List<WorksRecord> works;
        if (GROUP_UNKNOWN_ID.equals(seriesId)) {
            works = readDsl.selectFrom(Works.WORKS)
                    .where(visible.and(DSL.notExists(
                            DSL.selectOne().from(WorkSeries.WORK_SERIES).where(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                    )))
                    .orderBy(Works.WORKS.SORT_TITLE.asc())
                    .fetch();
        } else {
            works = readDsl.select(Works.WORKS.fields())
                    .from(Works.WORKS)
                    .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                    .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(seriesId).and(visible))
                    .orderBy(WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast(), Works.WORKS.SORT_TITLE.asc())
                    .fetchInto(WorksRecord.class);
        }
        List<Map<String, Object>> dtos = works.stream().map(w -> buildBookDto(principal, w, seriesId, clean)).toList();
        return paginate(dtos, page, size);
    }

    public Map<String, Object> listBooks(YolkPrincipal principal, String libraryId, String search, int page, int size, boolean clean) {
        Condition cond = securityScope.visibleWorksCondition(principal);
        if (libraryId != null && !libraryId.isBlank()) cond = cond.and(Works.WORKS.LIBRARY_ID.eq(libraryId));
        if (search != null && !search.isBlank()) {
            cond = cond.and(Works.WORKS.TITLE.containsIgnoreCase(search.trim()));
        }
        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(cond)
                .orderBy(Works.WORKS.ADDED_AT.desc())
                .fetch();
        List<Map<String, Object>> dtos = works.stream().map(w -> buildBookDto(principal, w, resolveSeriesIdForWork(w.getId()), clean)).toList();
        return paginate(dtos, page, size);
    }

    public Map<String, Object> getBook(YolkPrincipal principal, String bookId, boolean clean) {
        WorksRecord work = requireVisibleWork(principal, bookId);
        return buildBookDto(principal, work, resolveSeriesIdForWork(bookId), clean);
    }

    public List<Map<String, Object>> listBookPages(YolkPrincipal principal, String bookId) throws IOException {
        MediaFilesRecord mf = requirePrimaryFile(principal, bookId);
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        String type = mf.getFileType() == null ? "" : mf.getFileType().toUpperCase(Locale.ROOT);

        if ("PDF".equals(type)) {
            List<Map<String, Object>> pages = new ArrayList<>();
            try (PDDocument doc = Loader.loadPDF(resolved.diskPath().toFile())) {
                int count = doc.getNumberOfPages();
                for (int i = 0; i < count; i++) {
                    PDPage pg = doc.getPage(i);
                    int w = Math.max(1, (int) Math.round(pg.getMediaBox().getWidth() * (150.0 / 72.0)));
                    int h = Math.max(1, (int) Math.round(pg.getMediaBox().getHeight() * (150.0 / 72.0)));
                    pages.add(Map.of(
                            "number", i + 1,
                            "fileName", "page-" + (i + 1) + ".png",
                            "mediaType", "image/png",
                            "width", w,
                            "height", h,
                            "sizeBytes", 0L
                    ));
                }
            }
            return pages;
        }

        if ("CBZ".equals(type) || resolved.diskPath().toString().toLowerCase(Locale.ROOT).endsWith(".cbz")) {
            List<Map<String, Object>> pages = new ArrayList<>();
            try (ZipFile zip = new ZipFile(resolved.diskPath().toFile())) {
                List<String> names = listSortedZipImages(zip);
                for (int i = 0; i < names.size(); i++) {
                    String name = names.get(i);
                    ZipEntry ze = zip.getEntry(name);
                    pages.add(Map.of(
                            "number", i + 1,
                            "fileName", name,
                            "mediaType", guessImageMime(name),
                            "width", 0,
                            "height", 0,
                            "sizeBytes", ze != null ? Math.max(0L, ze.getSize()) : 0L
                    ));
                }
            }
            return pages;
        }

        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Page streaming is supported for CBZ and PDF formats (got " + type + ")");
    }

    public RenderedPage getBookPage(YolkPrincipal principal, String bookId, int pageNumber, String convert) throws IOException {
        if (pageNumber < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Komga page numbers are 1-based");
        }
        MediaFilesRecord mf = requirePrimaryFile(principal, bookId);
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        String type = mf.getFileType() == null ? "" : mf.getFileType().toUpperCase(Locale.ROOT);

        if ("PDF".equals(type)) {
            Path cacheDir = properties.configPath().resolve("cache/komga-pdf").resolve(mf.getId());
            Files.createDirectories(cacheDir);
            Path cachedPng = cacheDir.resolve("page-" + pageNumber + ".png");
            byte[] pngBytes;
            if (Files.isRegularFile(cachedPng)) {
                pngBytes = Files.readAllBytes(cachedPng);
            } else {
                try (PDDocument doc = Loader.loadPDF(resolved.diskPath().toFile())) {
                    if (pageNumber > doc.getNumberOfPages()) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Page out of range");
                    }
                    PDFRenderer renderer = new PDFRenderer(doc);
                    BufferedImage img = renderer.renderImageWithDPI(pageNumber - 1, 150f, ImageType.RGB);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    ImageIO.write(img, "png", baos);
                    pngBytes = baos.toByteArray();
                    Files.write(cachedPng, pngBytes);
                }
            }
            if ("jpeg".equalsIgnoreCase(convert) || "jpg".equalsIgnoreCase(convert)) {
                return convertImage(pngBytes, "jpeg", "page-" + pageNumber + ".jpg");
            }
            return new RenderedPage(pngBytes, "image/png", "page-" + pageNumber + ".png");
        }

        if ("CBZ".equals(type) || resolved.diskPath().toString().toLowerCase(Locale.ROOT).endsWith(".cbz")) {
            try (ZipFile zip = new ZipFile(resolved.diskPath().toFile())) {
                List<String> names = listSortedZipImages(zip);
                if (pageNumber > names.size()) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Page out of range");
                }
                String name = names.get(pageNumber - 1);
                ZipEntry ze = zip.getEntry(name);
                byte[] raw = zip.getInputStream(ze).readAllBytes();
                if ("png".equalsIgnoreCase(convert)) {
                    return convertImage(raw, "png", "page-" + pageNumber + ".png");
                }
                if ("jpeg".equalsIgnoreCase(convert) || "jpg".equalsIgnoreCase(convert)) {
                    return convertImage(raw, "jpeg", "page-" + pageNumber + ".jpg");
                }
                return new RenderedPage(raw, guessImageMime(name), name);
            }
        }

        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Unsupported format for Komga page streaming: " + type);
    }

    public Path resolveBookFile(YolkPrincipal principal, String bookId) {
        MediaFilesRecord mf = requirePrimaryFile(principal, bookId);
        return fileResolver.resolveForRead(principal, mf.getId()).diskPath();
    }

    @Transactional
    public void updateReadProgress(YolkPrincipal principal, String bookId, Integer page, Boolean completed) {
        WorksRecord work = requireVisibleWork(principal, bookId);
        MediaFilesRecord mf = requirePrimaryFile(principal, bookId);
        int totalPages = work.getPageCount() != null && work.getPageCount() > 0 ? work.getPageCount() : 100;
        int curPage = page != null ? Math.max(1, page) : (Boolean.TRUE.equals(completed) ? totalPages : 1);
        boolean done = Boolean.TRUE.equals(completed) || curPage >= totalPages;
        double pct = done ? 100.0 : Math.min(99.9, (curPage * 100.0) / totalPages);
        String readStatus = done ? "READ" : "READING";
        String now = Instant.now().toString();

        writeDsl.insertInto(UserFileProgress.USER_FILE_PROGRESS)
                .set(UserFileProgress.USER_FILE_PROGRESS.USER_ID, principal.userId())
                .set(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID, mf.getId())
                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, bookId)
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, String.valueOf(curPage))
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, "KOMGA")
                .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, "Komga Client")
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .onConflict(UserFileProgress.USER_FILE_PROGRESS.USER_ID, UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID)
                .doUpdate()
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, String.valueOf(curPage))
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, "KOMGA")
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .execute();

        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, bookId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, readStatus)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, done ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .doUpdate()
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, readStatus)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, pct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, done ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
    }

    @Transactional
    public void deleteReadProgress(YolkPrincipal principal, String bookId) {
        requireVisibleWork(principal, bookId);
        writeDsl.deleteFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.WORK_ID.eq(bookId))
                .execute();
        writeDsl.deleteFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(bookId))
                .execute();
    }

    public Map<String, Object> listCollections(YolkPrincipal principal, int page, int size) {
        List<Map<String, Object>> cols = new ArrayList<>();
        // Standard shelves
        List<ShelvesRecord> shelves = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .fetch();
        for (ShelvesRecord s : shelves) {
            List<String> workIds = readDsl.select(ShelfItems.SHELF_ITEMS.WORK_ID)
                    .from(ShelfItems.SHELF_ITEMS)
                    .join(Works.WORKS).on(Works.WORKS.ID.eq(ShelfItems.SHELF_ITEMS.WORK_ID))
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(s.getId()).and(securityScope.visibleWorksCondition(principal)))
                    .fetchInto(String.class);
            cols.add(Map.of(
                    "id", "shelf:" + s.getId(),
                    "name", s.getName(),
                    "ordered", true,
                    "seriesIds", resolveSeriesIdsForWorks(workIds),
                    "createdDate", s.getCreatedAt(),
                    "lastModifiedDate", s.getUpdatedAt()
            ));
        }
        // Magic shelves
        List<MagicShelvesRecord> magic = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.USER_ID.eq(principal.userId())
                        .or(MagicShelves.MAGIC_SHELVES.IS_PUBLIC.eq(1))
                        .or(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1)))
                .orderBy(MagicShelves.MAGIC_SHELVES.NAME.asc())
                .fetch();
        for (MagicShelvesRecord ms : magic) {
            List<String> workIds = magicShelfService.evaluateWorkIds(principal, ms.getId());
            cols.add(Map.of(
                    "id", "magic:" + ms.getId(),
                    "name", ms.getName(),
                    "ordered", false,
                    "seriesIds", resolveSeriesIdsForWorks(workIds),
                    "createdDate", ms.getCreatedAt(),
                    "lastModifiedDate", ms.getUpdatedAt()
            ));
        }
        return paginate(cols, page, size);
    }

    // -------------------------------------------------------------------------
    // DTO Builders & Helpers
    // -------------------------------------------------------------------------

    private Map<String, Object> buildSeriesDto(
            String id, String libraryId, String name, String sortName, String description,
            int booksCount, String created, String updated, boolean clean
    ) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("status", "ONGOING");
        meta.put("title", name);
        meta.put("titleSort", sortName != null ? sortName : name);
        if (!clean) {
            meta.put("summary", description != null ? description : "");
            meta.put("genres", List.of());
            meta.put("tags", List.of());
        } else {
            meta.put("summary", "");
        }

        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", id);
        dto.put("libraryId", libraryId);
        dto.put("name", name);
        dto.put("booksCount", booksCount);
        dto.put("booksReadCount", 0);
        dto.put("booksUnreadCount", booksCount);
        dto.put("booksInProgressCount", 0);
        dto.put("created", created);
        dto.put("lastModified", updated);
        dto.put("metadata", meta);
        dto.put("cleanMode", clean);
        return dto;
    }

    private Map<String, Object> buildBookDto(YolkPrincipal principal, WorksRecord work, String seriesId, boolean clean) {
        MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()))
                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc())
                .limit(1)
                .fetchOne();

        UserWorkProgressRecord wp = readDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(work.getId()))
                .fetchOne();
        UserFileProgressRecord fp = mf == null ? null : readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                .fetchOne();

        Map<String, Object> media = new LinkedHashMap<>();
        media.put("status", "READY");
        media.put("mediaType", mf != null ? eu.pajonti.yolk.protocols.opds.OpdsFeedService.mimeForFormat(mf.getFileType()) : "application/octet-stream");
        media.put("pagesCount", work.getPageCount() != null && work.getPageCount() > 0 ? work.getPageCount() : 1);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("title", work.getTitle());
        meta.put("number", "1");
        meta.put("numberSort", 1.0);
        if (!clean) {
            meta.put("summary", work.getDescription() != null ? work.getDescription() : "");
            List<String> authors = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                    .from(Contributors.CONTRIBUTORS)
                    .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(work.getId()))
                    .fetchInto(String.class);
            meta.put("authors", authors.stream().map(a -> Map.of("name", a, "role", "writer")).toList());
            meta.put("tags", readDsl.select(Taxonomies.TAXONOMIES.NAME)
                    .from(Taxonomies.TAXONOMIES)
                    .join(WorkTaxonomies.WORK_TAXONOMIES).on(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(Taxonomies.TAXONOMIES.ID))
                    .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(work.getId()))
                    .fetchInto(String.class));
        } else {
            meta.put("summary", "");
            meta.put("authors", List.of());
            meta.put("tags", List.of());
        }

        Map<String, Object> readProgress = null;
        if (wp != null && (wp.getProgressPercent() > 0 || "READ".equals(wp.getReadStatus()))) {
            int pNum = 1;
            if (fp != null && fp.getPositionData() != null) {
                try { pNum = Integer.parseInt(fp.getPositionData()); } catch (NumberFormatException ignored) {}
            }
            readProgress = Map.of(
                    "page", pNum,
                    "completed", "READ".equals(wp.getReadStatus()),
                    "readDate", wp.getLastReadAt() != null ? wp.getLastReadAt() : wp.getUpdatedAt()
            );
        }

        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", work.getId());
        dto.put("seriesId", seriesId != null ? seriesId : GROUP_UNKNOWN_ID);
        dto.put("libraryId", work.getLibraryId());
        dto.put("name", work.getTitle());
        dto.put("sizeBytes", mf != null ? mf.getSizeBytes() : 0L);
        dto.put("created", work.getAddedAt());
        dto.put("lastModified", work.getUpdatedAt());
        dto.put("media", media);
        dto.put("metadata", meta);
        dto.put("readProgress", readProgress);
        dto.put("cleanMode", clean);
        return dto;
    }

    private WorksRecord requireVisibleWork(YolkPrincipal principal, String workId) {
        WorksRecord w = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal)))
                .fetchOne();
        if (w == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Book not found");
        return w;
    }

    private MediaFilesRecord requirePrimaryFile(YolkPrincipal principal, String workId) {
        requireVisibleWork(principal, workId);
        MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc())
                .limit(1)
                .fetchOne();
        if (mf == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No file attached to book");
        return mf;
    }

    private String resolveSeriesIdForWork(String workId) {
        String sId = readDsl.select(WorkSeries.WORK_SERIES.SERIES_ID)
                .from(WorkSeries.WORK_SERIES)
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .limit(1)
                .fetchOneInto(String.class);
        return sId != null ? sId : GROUP_UNKNOWN_ID;
    }

    private List<String> resolveSeriesIdsForWorks(List<String> workIds) {
        if (workIds == null || workIds.isEmpty()) return List.of();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String wid : workIds) set.add(resolveSeriesIdForWork(wid));
        return new ArrayList<>(set);
    }

    private static List<String> listSortedZipImages(ZipFile zip) {
        List<String> names = new ArrayList<>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry ze = entries.nextElement();
            if (ze.isDirectory()) continue;
            String n = ze.getName();
            if (n.contains("__MACOSX") || n.startsWith(".")) continue;
            int dot = n.lastIndexOf('.');
            if (dot > 0 && IMAGE_EXTS.contains(n.substring(dot + 1).toLowerCase(Locale.ROOT))) {
                names.add(n);
            }
        }
        names.sort(String::compareToIgnoreCase);
        return names;
    }

    private static String guessImageMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    private static RenderedPage convertImage(byte[] raw, String fmt, String fileName) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(raw));
        if (img == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Could not decode page image");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, fmt, baos);
        return new RenderedPage(baos.toByteArray(), "png".equals(fmt) ? "image/png" : "image/jpeg", fileName);
    }

    private static Map<String, Object> paginate(List<Map<String, Object>> all, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size <= 0 ? 20 : size, 1, 200);
        int start = Math.min(safePage * safeSize, all.size());
        int end = Math.min(start + safeSize, all.size());
        int totalPages = all.isEmpty() ? 0 : (int) Math.ceil((double) all.size() / safeSize);
        return Map.of(
                "content", all.subList(start, end),
                "totalElements", all.size(),
                "totalPages", totalPages,
                "number", safePage,
                "size", safeSize,
                "first", safePage == 0,
                "last", end >= all.size()
        );
    }
}
