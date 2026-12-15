package eu.pajonti.yolk.ingestion;

import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.ComicMetadata;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.Editions;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Transactional catalog upsert engine persisting Works, Editions, Dual-Slot MediaFiles,
 * Checksums (partialMD5 history), Contributors, Series, Taxonomies, ComicMetadata, Covers and FTS5 sync fields.
 */
@Service
public class WorkUpsertService {

    private static final Logger log = LoggerFactory.getLogger(WorkUpsertService.class);

    private final DSLContext writeDsl;
    private final CoverStorageService coverStorage;

    public WorkUpsertService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            CoverStorageService coverStorage
    ) {
        this.writeDsl = writeDsl;
        this.coverStorage = coverStorage;
    }

    @Transactional
    public String upsertFileWork(
            String libraryId,
            String libraryRootId,
            String existingWorkId,
            Path absolutePath,
            String relPath,
            FormatSniffer.DetectedFormat format,
            String slot,
            String role,
            boolean isFolderBased,
            ExtractedMetadata meta
    ) {
        String now = Instant.now().toString();
        String workId = existingWorkId != null ? existingWorkId : UUID.randomUUID().toString();
        boolean isNewWork = existingWorkId == null;

        String title = meta.getTitle() != null && !meta.getTitle().isBlank()
                ? TextNormalizer.toCanonicalNfc(meta.getTitle())
                : absolutePath.getFileName().toString();
        String sortTitle = TextNormalizer.titleSortKey(title);
        String mediaMode = "AUDIOBOOK".equals(slot) ? "AUDIOBOOK" : ("COMIC".equals(slot) ? "COMIC" : "EBOOK");

        if (isNewWork) {
            writeDsl.insertInto(Works.WORKS)
                    .set(Works.WORKS.ID, workId)
                    .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                    .set(Works.WORKS.LIBRARY_ID, libraryId)
                    .set(Works.WORKS.LIBRARY_ROOT_ID, libraryRootId)
                    .set(Works.WORKS.MEDIA_MODE, mediaMode)
                    .set(Works.WORKS.IS_PHYSICAL, 0)
                    .set(Works.WORKS.TITLE, title)
                    .set(Works.WORKS.SORT_TITLE, sortTitle)
                    .set(Works.WORKS.SUBTITLE, meta.getSubtitle())
                    .set(Works.WORKS.DESCRIPTION, meta.getDescription())
                    .set(Works.WORKS.PUBLISHER, meta.getPublisher())
                    .set(Works.WORKS.PUBLISHED_DATE, meta.getPublishedDate())
                    .set(Works.WORKS.PUBLISHED_YEAR, meta.getPublishedYear())
                    .set(Works.WORKS.PAGE_COUNT, meta.getPageCount())
                    .set(Works.WORKS.LANGUAGE, meta.getLanguage())
                    .set(Works.WORKS.AGE_RATING, meta.getAgeRating())
                    .set(Works.WORKS.CONTENT_RATING, meta.getContentRating())
                    .set(Works.WORKS.EXPLICIT, meta.isExplicit() ? 1 : 0)
                    .set(Works.WORKS.ABRIDGED, meta.isAbridged() ? 1 : 0)
                    .set(Works.WORKS.DURATION_SECONDS, meta.getDurationSeconds())
                    .set(Works.WORKS.IS_MISSING, 0)
                    .set(Works.WORKS.ADDED_AT, now)
                    .set(Works.WORKS.SCANNED_AT, now)
                    .set(Works.WORKS.UPDATED_AT, now)
                    .execute();
        } else {
            // Recompute dual-slot media_mode (e.g. EBOOK + AUDIOBOOK -> BOTH)
            String existingMode = writeDsl.select(Works.WORKS.MEDIA_MODE)
                    .from(Works.WORKS)
                    .where(Works.WORKS.ID.eq(workId))
                    .fetchOne(0, String.class);
            String mergedMode = mergeMediaMode(existingMode, mediaMode);
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.MEDIA_MODE, mergedMode)
                    .set(Works.WORKS.IS_MISSING, 0)
                    .set(Works.WORKS.SCANNED_AT, now)
                    .set(Works.WORKS.UPDATED_AT, now)
                    .where(Works.WORKS.ID.eq(workId))
                    .execute();
        }

        // Upsert media_file record
        long sizeBytes = 0;
        long mtimeMs = 0;
        Long inode = null;
        try {
            if (Files.isRegularFile(absolutePath)) {
                sizeBytes = Files.size(absolutePath);
                mtimeMs = Files.getLastModifiedTime(absolutePath).toMillis();
                inode = HardlinkSafeWriter.readInode(absolutePath);
            } else if (Files.isDirectory(absolutePath)) {
                mtimeMs = Files.getLastModifiedTime(absolutePath).toMillis();
                inode = HardlinkSafeWriter.readInode(absolutePath);
            }
        } catch (Exception ignored) {
            // Best effort stat
        }

        MediaFilesRecord existingFile = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId).and(MediaFiles.MEDIA_FILES.REL_PATH.eq(relPath)))
                .fetchOne();

        String mediaFileId;
        if (existingFile == null) {
            mediaFileId = UUID.randomUUID().toString();
            writeDsl.insertInto(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.ID, mediaFileId)
                    .set(MediaFiles.MEDIA_FILES.WORK_ID, workId)
                    .set(MediaFiles.MEDIA_FILES.SLOT, slot)
                    .set(MediaFiles.MEDIA_FILES.ROLE, role)
                    .set(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED, isFolderBased ? 1 : 0)
                    .set(MediaFiles.MEDIA_FILES.FILE_TYPE, format.name())
                    .set(MediaFiles.MEDIA_FILES.EXTENSION, format.canonicalExtension())
                    .set(MediaFiles.MEDIA_FILES.IS_FIXED_LAYOUT, meta.isFixedLayout() ? 1 : 0)
                    .set(MediaFiles.MEDIA_FILES.REL_PATH, relPath)
                    .set(MediaFiles.MEDIA_FILES.FILE_NAME, absolutePath.getFileName().toString())
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, sizeBytes)
                    .set(MediaFiles.MEDIA_FILES.INODE, inode)
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, mtimeMs)
                    .set(MediaFiles.MEDIA_FILES.DURATION_SECONDS, meta.getDurationSeconds())
                    .set(MediaFiles.MEDIA_FILES.BITRATE, meta.getBitrate())
                    .set(MediaFiles.MEDIA_FILES.SAMPLE_RATE, meta.getSampleRate())
                    .set(MediaFiles.MEDIA_FILES.CHANNELS, meta.getChannels())
                    .set(MediaFiles.MEDIA_FILES.CODEC, meta.getCodec())
                    .set(MediaFiles.MEDIA_FILES.CHAPTER_COUNT, meta.getChapterCount())
                    .set(MediaFiles.MEDIA_FILES.CHAPTERS_JSON, meta.getChaptersJson())
                    .set(MediaFiles.MEDIA_FILES.AUDIO_TRACKS_JSON, meta.getAudioTracksJson())
                    .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                    .set(MediaFiles.MEDIA_FILES.ADDED_AT, now)
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                    .execute();
        } else {
            mediaFileId = existingFile.getId();
            writeDsl.update(MediaFiles.MEDIA_FILES)
                    .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, sizeBytes)
                    .set(MediaFiles.MEDIA_FILES.INODE, inode)
                    .set(MediaFiles.MEDIA_FILES.MTIME_MS, mtimeMs)
                    .set(MediaFiles.MEDIA_FILES.IS_MISSING, 0)
                    .set(MediaFiles.MEDIA_FILES.DURATION_SECONDS, meta.getDurationSeconds())
                    .set(MediaFiles.MEDIA_FILES.CHAPTER_COUNT, meta.getChapterCount())
                    .set(MediaFiles.MEDIA_FILES.CHAPTERS_JSON, meta.getChaptersJson())
                    .set(MediaFiles.MEDIA_FILES.AUDIO_TRACKS_JSON, meta.getAudioTracksJson())
                    .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                    .execute();
        }

        // Record KOReader partialMD5 checksum history for regular files
        if (Files.isRegularFile(absolutePath)) {
            recordPartialMd5(mediaFileId, workId, absolutePath, now);
        }

        // Persist relations & metadata
        attachMetadataRelationsOn(writeDsl, workId, meta, now);

        // Store extracted cover if present
        if (meta.getCoverBytes() != null && meta.getCoverBytes().length > 64) {
            try {
                CoverStorageService.CoverSlot coverSlot = "AUDIOBOOK".equals(slot)
                        ? CoverStorageService.CoverSlot.AUDIO
                        : meta.getCoverSlot();
                CoverStorageService.StoredCover stored = coverStorage.storeCoverBytes(workId, coverSlot, meta.getCoverBytes());
                if (coverSlot == CoverStorageService.CoverSlot.AUDIO) {
                    writeDsl.update(Works.WORKS)
                            .set(Works.WORKS.AUDIO_COVER_PATH, stored.relativePath())
                            .set(Works.WORKS.AUDIO_COVER_HASH, stored.hash())
                            .where(Works.WORKS.ID.eq(workId))
                            .execute();
                } else {
                    writeDsl.update(Works.WORKS)
                            .set(Works.WORKS.BOOK_COVER_PATH, stored.relativePath())
                            .set(Works.WORKS.BOOK_COVER_HASH, stored.hash())
                            .where(Works.WORKS.ID.eq(workId))
                            .execute();
                }
            } catch (Exception e) {
                log.debug("Cover storage skipped for work {}: {}", workId, e.getMessage());
            }
        }

        refreshFtsSummaryColumnsOn(writeDsl, workId);
        return workId;
    }

    public void attachMetadataRelationsOn(DSLContext dsl, String workId, ExtractedMetadata meta, String now) {
        // Default edition if ISBN/ASIN/publisher present and no edition exists yet
        if ((meta.getIsbn13() != null || meta.getIsbn10() != null || meta.getAsin() != null || meta.getPublisher() != null)
                && !dsl.fetchExists(Editions.EDITIONS, Editions.EDITIONS.WORK_ID.eq(workId))) {
            dsl.insertInto(Editions.EDITIONS)
                    .set(Editions.EDITIONS.ID, UUID.randomUUID().toString())
                    .set(Editions.EDITIONS.WORK_ID, workId)
                    .set(Editions.EDITIONS.PROVIDER, "LOCAL")
                    .set(Editions.EDITIONS.TITLE, meta.getTitle())
                    .set(Editions.EDITIONS.ISBN10, meta.getIsbn10())
                    .set(Editions.EDITIONS.ISBN13, meta.getIsbn13())
                    .set(Editions.EDITIONS.ASIN, meta.getAsin())
                    .set(Editions.EDITIONS.PUBLISHER, meta.getPublisher())
                    .set(Editions.EDITIONS.PUBLISH_DATE, meta.getPublishedDate())
                    .set(Editions.EDITIONS.PAGE_COUNT, meta.getPageCount())
                    .set(Editions.EDITIONS.LANGUAGE, meta.getLanguage())
                    .set(Editions.EDITIONS.DURATION_SECONDS, meta.getDurationSeconds())
                    .set(Editions.EDITIONS.IS_PRIMARY, 1)
                    .set(Editions.EDITIONS.CREATED_AT, now)
                    .set(Editions.EDITIONS.UPDATED_AT, now)
                    .execute();
        }

        // Identifiers
        upsertIdentifierOn(dsl, workId, "isbn13", meta.getIsbn13(), now);
        upsertIdentifierOn(dsl, workId, "isbn10", meta.getIsbn10(), now);
        upsertIdentifierOn(dsl, workId, "asin", meta.getAsin(), now);

        // Contributors: authors, narrators, comic creators by role
        int order = 0;
        for (String a : meta.getAuthors()) {
            linkContributorOn(dsl, workId, a, "AUTHOR", "AUTHOR", order++, now);
        }
        order = 0;
        for (String n : meta.getNarrators()) {
            linkContributorOn(dsl, workId, n, "NARRATOR", "NARRATOR", order++, now);
        }
        for (Map.Entry<String, Set<String>> e : meta.getComicCreatorsByRole().entrySet()) {
            order = 0;
            for (String name : e.getValue()) {
                linkContributorOn(dsl, workId, name, "COMIC_CREATOR", e.getKey(), order++, now);
            }
        }

        // Series
        if (meta.getSeriesName() != null && !meta.getSeriesName().isBlank()) {
            linkSeriesOn(dsl, workId, meta.getSeriesName(), meta.getSeriesPositionStr(), meta.getSeriesPositionNum(), "LOCAL", now);
        }

        // Taxonomies
        for (String c : meta.getCategories()) linkTaxonomyOn(dsl, workId, "CATEGORY", c, now);
        for (String t : meta.getTags()) linkTaxonomyOn(dsl, workId, "TAG", t, now);
        for (String m : meta.getMoods()) linkTaxonomyOn(dsl, workId, "MOOD", m, now);
        for (String ch : meta.getComicCharacters()) linkTaxonomyOn(dsl, workId, "COMIC_CHARACTER", ch, now);
        for (String tm : meta.getComicTeams()) linkTaxonomyOn(dsl, workId, "COMIC_TEAM", tm, now);
        for (String loc : meta.getComicLocations()) linkTaxonomyOn(dsl, workId, "COMIC_LOCATION", loc, now);

        // ComicMetadata
        if (meta.getComicInfo() != null) {
            ExtractedMetadata.ComicInfoData ci = meta.getComicInfo();
            dsl.insertInto(ComicMetadata.COMIC_METADATA)
                    .set(ComicMetadata.COMIC_METADATA.WORK_ID, workId)
                    .set(ComicMetadata.COMIC_METADATA.ISSUE_NUMBER, ci.issueNumber())
                    .set(ComicMetadata.COMIC_METADATA.VOLUME_NAME, ci.volumeName())
                    .set(ComicMetadata.COMIC_METADATA.VOLUME_NUMBER, ci.volumeNumber())
                    .set(ComicMetadata.COMIC_METADATA.STORY_ARC, ci.storyArc())
                    .set(ComicMetadata.COMIC_METADATA.STORY_ARC_NUMBER, ci.storyArcNumber())
                    .set(ComicMetadata.COMIC_METADATA.ALTERNATE_SERIES, ci.alternateSeries())
                    .set(ComicMetadata.COMIC_METADATA.ALTERNATE_ISSUE, ci.alternateIssue())
                    .set(ComicMetadata.COMIC_METADATA.IMPRINT, ci.imprint())
                    .set(ComicMetadata.COMIC_METADATA.COMIC_FORMAT, ci.comicFormat())
                    .set(ComicMetadata.COMIC_METADATA.BLACK_AND_WHITE, ci.blackAndWhite() ? 1 : 0)
                    .set(ComicMetadata.COMIC_METADATA.IS_MANGA, ci.manga() ? 1 : 0)
                    .set(ComicMetadata.COMIC_METADATA.READING_DIRECTION, ci.readingDirection())
                    .set(ComicMetadata.COMIC_METADATA.WEB_LINK, ci.webLink())
                    .set(ComicMetadata.COMIC_METADATA.NOTES, ci.notes())
                    .set(ComicMetadata.COMIC_METADATA.UPDATED_AT, now)
                    .onConflict(ComicMetadata.COMIC_METADATA.WORK_ID)
                    .doUpdate()
                    .set(ComicMetadata.COMIC_METADATA.ISSUE_NUMBER, ci.issueNumber())
                    .set(ComicMetadata.COMIC_METADATA.IS_MANGA, ci.manga() ? 1 : 0)
                    .set(ComicMetadata.COMIC_METADATA.READING_DIRECTION, ci.readingDirection())
                    .set(ComicMetadata.COMIC_METADATA.UPDATED_AT, now)
                    .execute();
        }
    }

    public void upsertIdentifierOn(DSLContext dsl, String workId, String providerType, String externalId, String now) {
        if (externalId == null || externalId.isBlank()) return;
        dsl.insertInto(WorkIdentifiers.WORK_IDENTIFIERS)
                .set(WorkIdentifiers.WORK_IDENTIFIERS.ID, UUID.randomUUID().toString())
                .set(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID, workId)
                .set(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE, providerType)
                .set(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID, externalId.trim())
                .set(WorkIdentifiers.WORK_IDENTIFIERS.CREATED_AT, now)
                .onConflictDoNothing()
                .execute();
    }

    public void linkContributorOn(DSLContext dsl, String workId, String rawName, String kind, String role, int sortOrder, String now) {
        String name = TextNormalizer.toCanonicalNfc(rawName);
        String norm = TextNormalizer.foldForSearch(name);
        if (norm.isEmpty()) return;

        String contributorId = dsl.select(Contributors.CONTRIBUTORS.ID)
                .from(Contributors.CONTRIBUTORS)
                .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm).and(Contributors.CONTRIBUTORS.KIND.eq(kind)))
                .fetchOne(0, String.class);
        if (contributorId == null) {
            contributorId = UUID.randomUUID().toString();
            dsl.insertInto(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.ID, contributorId)
                    .set(Contributors.CONTRIBUTORS.NAME, name)
                    .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(name))
                    .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                    .set(Contributors.CONTRIBUTORS.KIND, kind)
                    .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .execute();
        }

        dsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, workId)
                .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, contributorId)
                .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, role)
                .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, sortOrder)
                .onConflictDoNothing()
                .execute();
    }

    public void linkSeriesOn(DSLContext dsl, String workId, String rawTitle, String posStr, Double posNum, String source, String now) {
        String title = TextNormalizer.toCanonicalNfc(rawTitle);
        String norm = TextNormalizer.foldForSearch(title);
        if (norm.isEmpty()) return;

        String seriesId = dsl.select(Series.SERIES.ID)
                .from(Series.SERIES)
                .where(Series.SERIES.NORMALIZED_TITLE.eq(norm))
                .fetchOne(0, String.class);
        if (seriesId == null) {
            seriesId = UUID.randomUUID().toString();
            dsl.insertInto(Series.SERIES)
                    .set(Series.SERIES.ID, seriesId)
                    .set(Series.SERIES.TITLE, title)
                    .set(Series.SERIES.SORT_TITLE, TextNormalizer.titleSortKey(title))
                    .set(Series.SERIES.NORMALIZED_TITLE, norm)
                    .set(Series.SERIES.CREATED_AT, now)
                    .set(Series.SERIES.UPDATED_AT, now)
                    .execute();
        }

        dsl.insertInto(WorkSeries.WORK_SERIES)
                .set(WorkSeries.WORK_SERIES.WORK_ID, workId)
                .set(WorkSeries.WORK_SERIES.SERIES_ID, seriesId)
                .set(WorkSeries.WORK_SERIES.POSITION_STR, posStr)
                .set(WorkSeries.WORK_SERIES.POSITION_NUM, posNum)
                .set(WorkSeries.WORK_SERIES.SOURCE, source)
                .onConflict(WorkSeries.WORK_SERIES.WORK_ID, WorkSeries.WORK_SERIES.SERIES_ID)
                .doUpdate()
                .set(WorkSeries.WORK_SERIES.POSITION_STR, posStr)
                .set(WorkSeries.WORK_SERIES.POSITION_NUM, posNum)
                .execute();
    }

    public void linkTaxonomyOn(DSLContext dsl, String workId, String kind, String rawName, String now) {
        String name = TextNormalizer.toCanonicalNfc(rawName);
        String norm = TextNormalizer.foldForSearch(name);
        if (norm.isEmpty()) return;

        String taxId = dsl.select(Taxonomies.TAXONOMIES.ID)
                .from(Taxonomies.TAXONOMIES)
                .where(Taxonomies.TAXONOMIES.KIND.eq(kind).and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.eq(norm)))
                .fetchOne(0, String.class);
        if (taxId == null) {
            taxId = UUID.randomUUID().toString();
            dsl.insertInto(Taxonomies.TAXONOMIES)
                    .set(Taxonomies.TAXONOMIES.ID, taxId)
                    .set(Taxonomies.TAXONOMIES.KIND, kind)
                    .set(Taxonomies.TAXONOMIES.NAME, name)
                    .set(Taxonomies.TAXONOMIES.NORMALIZED_NAME, norm)
                    .set(Taxonomies.TAXONOMIES.CREATED_AT, now)
                    .execute();
        }

        dsl.insertInto(WorkTaxonomies.WORK_TAXONOMIES)
                .set(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID, workId)
                .set(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID, taxId)
                .onConflictDoNothing()
                .execute();
    }

    public void refreshFtsSummaryColumnsOn(DSLContext dsl, String workId) {
        List<String> authors = dsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .fetchInto(String.class);
        List<String> series = dsl.select(Series.SERIES.TITLE)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .fetchInto(String.class);
        List<String> tax = dsl.select(Taxonomies.TAXONOMIES.NAME)
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(workId))
                .fetchInto(String.class);
        List<String> ids = dsl.select(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .fetchInto(String.class);

        dsl.update(Works.WORKS)
                .set(Works.WORKS.FTS_AUTHORS_TEXT, String.join(" ", new LinkedHashSet<>(authors)))
                .set(Works.WORKS.FTS_SERIES_TEXT, String.join(" ", new LinkedHashSet<>(series)))
                .set(Works.WORKS.FTS_TAXONOMIES_TEXT, String.join(" ", new LinkedHashSet<>(tax)))
                .set(Works.WORKS.FTS_IDENTIFIERS_TEXT, String.join(" ", new LinkedHashSet<>(ids)))
                .where(Works.WORKS.ID.eq(workId))
                .execute();
    }

    public void recordPartialMd5(String mediaFileId, String workId, Path file, String now) {
        try {
            String md5 = KoReaderPartialMd5.computePartialMd5(file);
            boolean exists = writeDsl.fetchExists(
                    FileChecksums.FILE_CHECKSUMS,
                    FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId)
                            .and(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq("KOREADER_MD5"))
                            .and(FileChecksums.FILE_CHECKSUMS.CHECKSUM.eq(md5))
            );
            if (!exists) {
                writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                        .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                        .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, mediaFileId)
                        .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, workId)
                        .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, "KOREADER_MD5")
                        .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, md5)
                        .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, now)
                        .execute();
            }
        } catch (Exception e) {
            log.debug("Checksum calculation skipped for {}: {}", file.getFileName(), e.getMessage());
        }
    }

    private String mergeMediaMode(String existing, String incoming) {
        if (existing == null || existing.equals(incoming)) return incoming;
        if ("BOTH".equals(existing)) return "BOTH";
        if (("AUDIOBOOK".equals(existing) && !"AUDIOBOOK".equals(incoming))
                || (!"AUDIOBOOK".equals(existing) && "AUDIOBOOK".equals(incoming))) {
            return "BOTH";
        }
        return existing;
    }
}
