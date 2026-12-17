package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.audio.AudioCapabilityNegotiator;
import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastEpisodesRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastsRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * Clean-room mapper converting Yolk catalog/audio/podcast models into Audiobookshelf REST JSON payloads
 * compatible with Plappa, ShelfPlayer, Lissen, SoundLeaf and AudioBooth.
 */
@Component
public class AbsPayloadMapper {

    private final DSLContext readDsl;
    private final AudioPlaybackService playbackService;
    private final ObjectMapper objectMapper;

    public AbsPayloadMapper(
            @Qualifier("readDsl") DSLContext readDsl,
            AudioPlaybackService playbackService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.playbackService = playbackService;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> mapLibrary(LibrariesRecord lib) {
        String absMediaType = "PODCAST".equalsIgnoreCase(lib.getMediaType()) ? "podcast" : "book";
        List<Map<String, Object>> folders = readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(lib.getId()))
                .fetch(r -> Map.<String, Object>of(
                        "id", r.getId(),
                        "fullPath", r.getPath(),
                        "libraryId", lib.getId(),
                        "addedAt", AbsTokenService.parseEpochMs(r.getCreatedAt())
                ));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", lib.getId());
        m.put("name", lib.getName());
        m.put("folders", folders);
        m.put("displayOrder", lib.getDisplayOrder());
        m.put("icon", "podcast".equals(absMediaType) ? "podcast" : "audiobookshelf");
        m.put("mediaType", absMediaType);
        m.put("provider", "audible");
        m.put("settings", Map.of("coverAspectRatio", 1, "disableWatcher", false));
        m.put("createdAt", AbsTokenService.parseEpochMs(lib.getCreatedAt()));
        m.put("lastUpdate", AbsTokenService.parseEpochMs(lib.getUpdatedAt()));
        return m;
    }

    public Map<String, Object> mapWorkItem(YolkPrincipal principal, WorksRecord work, MediaFilesRecord mf, boolean expanded) {
        List<String> authors = readContributors(work.getId(), "AUTHOR");
        List<String> narrators = readContributors(work.getId(), "NARRATOR");
        List<String> genres = readGenres(work.getId());
        List<Map<String, Object>> seriesList = readSeries(work.getId());
        String asin = readAsin(work.getId());

        double duration = mf != null && mf.getDurationSeconds() != null ? mf.getDurationSeconds() : 0.0;
        long size = mf != null && mf.getSizeBytes() != null ? mf.getSizeBytes() : 0L;
        List<AudioPlaybackService.AudioChapterView> chapters = mf != null
                ? playbackService.parseChapters(mf.getChaptersJson()) : List.of();
        List<Map<String, Object>> rawTracks = mf != null ? parseTrackList(mf.getAudioTracksJson()) : List.of();

        List<Map<String, Object>> absChapters = chapters.stream()
                .map(c -> Map.<String, Object>of(
                        "id", c.id(), "start", c.start(), "end", c.end(), "title", c.title()
                )).toList();

        List<Map<String, Object>> audioFiles = new ArrayList<>();
        String mime = mf != null ? AudioCapabilityNegotiator.mimeTypeForFormat(mf.getFileType()) : "audio/mpeg";
        if (!rawTracks.isEmpty()) {
            for (int i = 0; i < rawTracks.size(); i++) {
                var tr = rawTracks.get(i);
                double td = tr.get("duration") instanceof Number n ? n.doubleValue() : 0.0;
                String fn = String.valueOf(tr.getOrDefault("fileName", "track-" + i + ".mp3"));
                Map<String, Object> af = new LinkedHashMap<>();
                af.put("index", i + 1);
                af.put("ino", String.valueOf(i));
                af.put("metadata", Map.of("filename", fn, "ext", extensionWithDot(fn), "size", size / Math.max(1, rawTracks.size())));
                af.put("duration", td);
                af.put("mimeType", mime);
                af.put("codec", mf != null && mf.getCodec() != null ? mf.getCodec() : "mp3");
                af.put("bitRate", mf != null && mf.getBitrate() != null ? mf.getBitrate() : 128000);
                audioFiles.add(af);
            }
        } else if (mf != null) {
            Map<String, Object> af = new LinkedHashMap<>();
            af.put("index", 1);
            af.put("ino", "0");
            af.put("metadata", Map.of("filename", mf.getFileName(), "ext", "." + mf.getExtension(), "size", size));
            af.put("duration", duration);
            af.put("mimeType", mime);
            af.put("codec", mf.getCodec() != null ? mf.getCodec() : "mp3");
            af.put("bitRate", mf.getBitrate() != null ? mf.getBitrate() : 128000);
            audioFiles.add(af);
        }

        String authorName = authors.isEmpty() ? (work.getFtsAuthorsText() == null ? "" : work.getFtsAuthorsText()) : String.join(", ", authors);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", work.getTitle());
        metadata.put("titleIgnorePrefix", work.getSortTitle());
        metadata.put("subtitle", work.getSubtitle());
        metadata.put("authorName", authorName);
        metadata.put("authorNameLF", authorName);
        metadata.put("authors", authors.stream().map(a -> Map.<String, Object>of("id", a, "name", a)).toList());
        metadata.put("narratorName", String.join(", ", narrators));
        metadata.put("narrators", narrators);
        metadata.put("series", seriesList);
        metadata.put("seriesName", seriesList.isEmpty() ? "" : String.valueOf(seriesList.getFirst().get("name")));
        metadata.put("genres", genres);
        metadata.put("publishedYear", work.getPublishedYear() != null ? String.valueOf(work.getPublishedYear()) : null);
        metadata.put("publishedDate", work.getPublishedDate());
        metadata.put("publisher", work.getPublisher());
        metadata.put("description", work.getDescription());
        metadata.put("asin", asin);
        metadata.put("language", work.getLanguage());
        metadata.put("explicit", work.getExplicit() != null && work.getExplicit() == 1);

        Map<String, Object> media = new LinkedHashMap<>();
        media.put("id", mf != null ? mf.getId() : work.getId());
        media.put("libraryItemId", work.getId());
        media.put("metadata", metadata);
        media.put("coverPath", "/abs/api/items/" + work.getId() + "/cover");
        media.put("tags", genres);
        media.put("numTracks", audioFiles.size());
        media.put("numAudioFiles", audioFiles.size());
        media.put("numChapters", absChapters.size());
        media.put("duration", duration);
        media.put("size", size);
        if (expanded) {
            media.put("audioFiles", audioFiles);
            media.put("chapters", absChapters);
            media.put("tracks", buildAbsAudioTracks(work.getId(), audioFiles, mime, null));
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", work.getId());
        item.put("ino", work.getId());
        item.put("libraryId", work.getLibraryId());
        item.put("folderId", work.getLibraryRootId());
        item.put("path", mf != null ? mf.getRelPath() : work.getId());
        item.put("relPath", mf != null ? mf.getRelPath() : work.getId());
        item.put("isFile", mf != null && (mf.getIsFolderBased() == null || mf.getIsFolderBased() == 0));
        item.put("mediaType", "book");
        item.put("media", media);
        item.put("numFiles", audioFiles.size());
        item.put("size", size);
        item.put("addedAt", AbsTokenService.parseEpochMs(work.getAddedAt()));
        item.put("updatedAt", AbsTokenService.parseEpochMs(work.getUpdatedAt()));
        item.put("isMissing", false);
        item.put("isInvalid", false);

        if (expanded && principal != null && mf != null) {
            var fp = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                    .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                    .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                    .fetchOne();
            if (fp != null) {
                double pct = fp.getProgressPercent() == null ? 0.0 : fp.getProgressPercent();
                long ts = AbsTokenService.parseEpochMs(fp.getUpdatedAt());
                item.put("userMediaProgress", Map.of(
                        "id", work.getId(),
                        "libraryItemId", work.getId(),
                        "duration", duration,
                        "progress", Math.min(1.0, Math.max(0.0, pct / 100.0)),
                        "currentTime", fp.getCurrentTimeSeconds() == null ? 0.0 : fp.getCurrentTimeSeconds(),
                        "isFinished", pct >= 98.5,
                        "lastUpdate", ts
                ));
            }
        }
        return item;
    }

    public Map<String, Object> mapPodcastItem(YolkPrincipal principal, PodcastsRecord pod, boolean expanded) {
        List<PodcastEpisodesRecord> eps = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(pod.getId()))
                .and(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1))
                .orderBy(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT.desc())
                .fetch();

        List<Map<String, Object>> epList = new ArrayList<>();
        long totalSize = 0L;
        for (int i = 0; i < eps.size(); i++) {
            var e = eps.get(i);
            totalSize += e.getFileSizeBytes() == null ? 0L : e.getFileSizeBytes();
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("id", e.getId());
            em.put("libraryItemId", pod.getId());
            em.put("index", i + 1);
            em.put("season", e.getSeason() == null ? "" : e.getSeason());
            em.put("episode", e.getEpisodeNumber() == null ? "" : e.getEpisodeNumber());
            em.put("episodeType", e.getEpisodeType());
            em.put("title", e.getTitle());
            em.put("subtitle", e.getSubtitle() == null ? "" : e.getSubtitle());
            em.put("description", e.getDescription() == null ? "" : e.getDescription());
            em.put("pubDate", e.getPubDate());
            em.put("publishedAt", AbsTokenService.parseEpochMs(e.getPublishedAt()));
            em.put("duration", e.getDurationSeconds());
            em.put("size", e.getFileSizeBytes());
            em.put("audioFile", Map.of(
                    "index", 1,
                    "ino", e.getId(),
                    "duration", e.getDurationSeconds(),
                    "mimeType", e.getEnclosureType() == null ? "audio/mpeg" : e.getEnclosureType()
            ));
            em.put("chapters", playbackService.parseChapters(e.getChaptersJson()).stream()
                    .map(c -> Map.<String, Object>of("id", c.id(), "start", c.start(), "end", c.end(), "title", c.title()))
                    .toList());
            epList.add(em);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", pod.getTitle());
        metadata.put("author", pod.getAuthor());
        metadata.put("description", pod.getDescription());
        metadata.put("feedUrl", pod.getFeedUrl());
        metadata.put("imageUrl", pod.getImageUrl());
        metadata.put("itunesId", pod.getItunesId());
        metadata.put("language", pod.getLanguage());
        metadata.put("explicit", pod.getExplicit() == 1);
        metadata.put("type", pod.getPodcastType());

        Map<String, Object> media = new LinkedHashMap<>();
        media.put("id", pod.getId());
        media.put("libraryItemId", pod.getId());
        media.put("metadata", metadata);
        media.put("coverPath", "/abs/api/items/" + pod.getId() + "/cover");
        media.put("numEpisodes", eps.size());
        media.put("size", totalSize);
        if (expanded) {
            media.put("episodes", epList);
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", pod.getId());
        item.put("ino", pod.getId());
        item.put("libraryId", pod.getLibraryId());
        item.put("path", pod.getRelPath());
        item.put("relPath", pod.getRelPath());
        item.put("isFile", false);
        item.put("mediaType", "podcast");
        item.put("media", media);
        item.put("numFiles", eps.size());
        item.put("size", totalSize);
        item.put("addedAt", AbsTokenService.parseEpochMs(pod.getAddedAt()));
        item.put("updatedAt", AbsTokenService.parseEpochMs(pod.getUpdatedAt()));
        item.put("isMissing", false);
        item.put("isInvalid", false);
        return item;
    }

    public List<Map<String, Object>> buildAbsAudioTracks(
            String itemId, List<Map<String, Object>> audioFiles, String mime, String tokenQuery
    ) {
        String q = tokenQuery != null && !tokenQuery.isBlank() ? "?token=" + tokenQuery : "";
        List<Map<String, Object>> tracks = new ArrayList<>();
        double offset = 0.0;
        for (int i = 0; i < audioFiles.size(); i++) {
            var af = audioFiles.get(i);
            double dur = af.get("duration") instanceof Number n ? n.doubleValue() : 0.0;
            String ino = String.valueOf(af.getOrDefault("ino", String.valueOf(i)));
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("index", i + 1);
            t.put("startOffset", offset);
            t.put("duration", dur);
            t.put("title", "Track " + (i + 1));
            t.put("contentUrl", "/abs/api/items/" + itemId + "/file/" + ino + q);
            t.put("mimeType", mime);
            tracks.add(t);
            offset += dur;
        }
        return tracks;
    }

    private List<String> readContributors(String workId, String role) {
        return readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq(role))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);
    }

    private List<String> readGenres(String workId) {
        return readDsl.select(Taxonomies.TAXONOMIES.NAME)
                .from(WorkTaxonomies.WORK_TAXONOMIES)
                .join(Taxonomies.TAXONOMIES).on(Taxonomies.TAXONOMIES.ID.eq(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID))
                .where(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(workId))
                .fetchInto(String.class);
    }

    private List<Map<String, Object>> readSeries(String workId) {
        return readDsl.select(Series.SERIES.ID, Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_STR)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .fetch(r -> Map.<String, Object>of(
                        "id", r.value1(),
                        "name", r.value2(),
                        "sequence", r.value3() == null ? "" : r.value3()
                ));
    }

    private String readAsin(String workId) {
        String asin = readDsl.select(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.equalIgnoreCase("asin"))
                .limit(1).fetchOneInto(String.class);
        if (asin != null) return asin;
        return readDsl.select(Editions.EDITIONS.ASIN)
                .from(Editions.EDITIONS)
                .where(Editions.EDITIONS.WORK_ID.eq(workId))
                .and(Editions.EDITIONS.ASIN.isNotNull())
                .limit(1).fetchOneInto(String.class);
    }

    private List<Map<String, Object>> parseTrackList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String extensionWithDot(String fn) {
        int d = fn.lastIndexOf('.');
        return d > 0 ? fn.substring(d) : ".mp3";
    }
}
