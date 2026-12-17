package eu.pajonti.yolk.protocols.abs;

import eu.pajonti.yolk.audio.AudioCapabilityNegotiator;
import eu.pajonti.yolk.audio.AudioPlaybackService;
import eu.pajonti.yolk.audio.AudioStreamController;
import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.PodcastsRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.playlists.PlaylistService;
import eu.pajonti.yolk.podcasts.PodcastService;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * Audiobookshelf-compatible library, item, search, playlist, cover and Direct Play file endpoints under /abs/api.
 */
@RestController
@RequestMapping("/abs/api")
@Hidden
public class AbsLibraryController {

    private final DSLContext readDsl;
    private final LibraryService libraryService;
    private final CatalogSecurityScope securityScope;
    private final AbsPayloadMapper mapper;
    private final PlaylistService playlistService;
    private final PodcastService podcastService;
    private final CoverStorageService coverStorage;
    private final ReaderFileResolver fileResolver;
    private final AudioPlaybackService playbackService;
    private final AudioStreamController audioStreamController;

    public AbsLibraryController(
            @Qualifier("readDsl") DSLContext readDsl,
            LibraryService libraryService,
            CatalogSecurityScope securityScope,
            AbsPayloadMapper mapper,
            PlaylistService playlistService,
            PodcastService podcastService,
            CoverStorageService coverStorage,
            ReaderFileResolver fileResolver,
            AudioPlaybackService playbackService,
            AudioStreamController audioStreamController
    ) {
        this.readDsl = readDsl;
        this.libraryService = libraryService;
        this.securityScope = securityScope;
        this.mapper = mapper;
        this.playlistService = playlistService;
        this.podcastService = podcastService;
        this.coverStorage = coverStorage;
        this.fileResolver = fileResolver;
        this.playbackService = playbackService;
        this.audioStreamController = audioStreamController;
    }

    @GetMapping("/libraries")
    public Map<String, Object> listLibraries() {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        Set<String> allowed = libraryService.resolveAccessibleLibraryIds(p);
        List<LibrariesRecord> libs = readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.MEDIA_TYPE.in("AUDIOBOOK", "MIXED", "PODCAST"))
                .orderBy(Libraries.LIBRARIES.DISPLAY_ORDER.asc(), Libraries.LIBRARIES.NAME.asc())
                .fetch();
        List<Map<String, Object>> out = libs.stream()
                .filter(l -> p.isAdmin() || allowed.contains(l.getId()))
                .map(mapper::mapLibrary)
                .toList();
        return Map.of("libraries", out);
    }

    @GetMapping("/libraries/{id}/items")
    public Map<String, Object> listItems(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int limit
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        LibrariesRecord lib = requireAccessibleLibrary(p, id);
        int cap = limit <= 0 ? 50 : Math.min(limit, 200);
        int offset = Math.max(0, page) * cap;

        if ("PODCAST".equalsIgnoreCase(lib.getMediaType())) {
            int total = readDsl.selectCount().from(Podcasts.PODCASTS)
                    .where(Podcasts.PODCASTS.LIBRARY_ID.eq(id)).fetchOneInto(Integer.class);
            List<PodcastsRecord> rows = readDsl.selectFrom(Podcasts.PODCASTS)
                    .where(Podcasts.PODCASTS.LIBRARY_ID.eq(id))
                    .orderBy(Podcasts.PODCASTS.SORT_TITLE.asc())
                    .limit(cap).offset(offset).fetch();
            List<Map<String, Object>> results = rows.stream().map(r -> mapper.mapPodcastItem(p, r, false)).toList();
            return Map.of("results", results, "total", total, "limit", cap, "page", page, "minified", false, "collapseseries", false);
        }

        var cond = Works.WORKS.LIBRARY_ID.eq(id)
                .and(securityScope.visibleWorksCondition(p))
                .andExists(readDsl.selectOne().from(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID))
                        .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                        .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)));

        int total = readDsl.selectCount().from(Works.WORKS).where(cond).fetchOneInto(Integer.class);
        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(cond)
                .orderBy(Works.WORKS.SORT_TITLE.asc())
                .limit(cap).offset(offset).fetch();

        List<Map<String, Object>> results = new ArrayList<>();
        for (var w : works) {
            MediaFilesRecord mf = findPrimaryAudioFile(w.getId());
            results.add(mapper.mapWorkItem(p, w, mf, false));
        }
        return Map.of("results", results, "total", total, "limit", cap, "page", page, "minified", false, "collapseseries", false);
    }

    @GetMapping("/libraries/{id}/personalized")
    public List<Map<String, Object>> personalized(@PathVariable String id) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        LibrariesRecord lib = requireAccessibleLibrary(p, id);
        if ("PODCAST".equalsIgnoreCase(lib.getMediaType())) {
            var pods = readDsl.selectFrom(Podcasts.PODCASTS)
                    .where(Podcasts.PODCASTS.LIBRARY_ID.eq(id))
                    .orderBy(Podcasts.PODCASTS.ADDED_AT.desc()).limit(15).fetch();
            return List.of(Map.of(
                    "id", "recently-added",
                    "label", "Recently Added",
                    "type", "podcast",
                    "entities", pods.stream().map(r -> mapper.mapPodcastItem(p, r, false)).toList()
            ));
        }

        List<WorksRecord> recent = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.LIBRARY_ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                .andExists(readDsl.selectOne().from(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID))
                        .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK")))
                .orderBy(Works.WORKS.ADDED_AT.desc()).limit(15).fetch();
        List<Map<String, Object>> recentItems = recent.stream()
                .map(w -> mapper.mapWorkItem(p, w, findPrimaryAudioFile(w.getId()), false))
                .toList();

        return List.of(Map.of(
                "id", "recently-added",
                "label", "Recently Added",
                "type", "book",
                "entities", recentItems
        ));
    }

    @GetMapping("/libraries/{id}/series")
    public Map<String, Object> series(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int limit
    ) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        requireAccessibleLibrary(p, id);
        var rows = readDsl.selectDistinct(Series.SERIES.ID, Series.SERIES.TITLE)
                .from(Series.SERIES)
                .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkSeries.WORK_SERIES.WORK_ID))
                .where(Works.WORKS.LIBRARY_ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                .orderBy(Series.SERIES.SORT_TITLE.asc())
                .fetch();

        List<Map<String, Object>> results = new ArrayList<>();
        for (var r : rows) {
            var books = readDsl.select(Works.WORKS.fields())
                    .from(Works.WORKS)
                    .join(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.WORK_ID.eq(Works.WORKS.ID))
                    .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(r.value1()))
                    .and(Works.WORKS.LIBRARY_ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                    .fetchInto(WorksRecord.class);
            results.add(Map.of(
                    "id", r.value1(),
                    "name", r.value2(),
                    "books", books.stream().map(w -> mapper.mapWorkItem(p, w, findPrimaryAudioFile(w.getId()), false)).toList()
            ));
        }
        return Map.of("results", results, "total", results.size(), "limit", limit, "page", page);
    }

    @GetMapping("/libraries/{id}/authors")
    public Map<String, Object> authors(@PathVariable String id) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        requireAccessibleLibrary(p, id);
        var rows = readDsl.selectDistinct(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.DESCRIPTION)
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .join(Works.WORKS).on(Works.WORKS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                .where(Works.WORKS.LIBRARY_ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR"))
                .orderBy(Contributors.CONTRIBUTORS.SORT_NAME.asc())
                .fetch();
        List<Map<String, Object>> out = rows.stream().map(r -> Map.<String, Object>of(
                "id", r.value1(),
                "name", r.value2(),
                "description", r.value3() == null ? "" : r.value3()
        )).toList();
        return Map.of("authors", out);
    }

    @GetMapping("/libraries/{id}/search")
    public Map<String, Object> search(@PathVariable String id, @RequestParam(defaultValue = "") String q) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        LibrariesRecord lib = requireAccessibleLibrary(p, id);
        String needle = q == null ? "" : q.trim();
        if (needle.isEmpty()) {
            return Map.of("book", List.of(), "podcast", List.of(), "authors", List.of(), "series", List.of());
        }
        String like = "%" + needle.toLowerCase(Locale.ROOT) + "%";

        if ("PODCAST".equalsIgnoreCase(lib.getMediaType())) {
            var pods = readDsl.selectFrom(Podcasts.PODCASTS)
                    .where(Podcasts.PODCASTS.LIBRARY_ID.eq(id))
                    .and(org.jooq.impl.DSL.lower(Podcasts.PODCASTS.TITLE).like(like))
                    .limit(20).fetch();
            return Map.of(
                    "book", List.of(),
                    "podcast", pods.stream().map(r -> Map.of("libraryItem", mapper.mapPodcastItem(p, r, false))).toList(),
                    "authors", List.of(),
                    "series", List.of()
            );
        }

        var works = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.LIBRARY_ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                .and(org.jooq.impl.DSL.lower(Works.WORKS.TITLE).like(like)
                        .or(org.jooq.impl.DSL.lower(org.jooq.impl.DSL.coalesce(Works.WORKS.FTS_AUTHORS_TEXT, "")).like(like)))
                .limit(20).fetch();
        List<Map<String, Object>> bookMatches = works.stream()
                .map(w -> Map.<String, Object>of("libraryItem", mapper.mapWorkItem(p, w, findPrimaryAudioFile(w.getId()), false)))
                .toList();
        return Map.of("book", bookMatches, "podcast", List.of(), "authors", List.of(), "series", List.of());
    }

    @GetMapping("/libraries/{id}/playlists")
    public Map<String, Object> playlists(@PathVariable String id) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        requireAccessibleLibrary(p, id);
        var pls = playlistService.listPlaylists(p, null);
        List<Map<String, Object>> results = pls.stream().map(pl -> Map.<String, Object>of(
                "id", pl.id(),
                "libraryId", id,
                "userId", pl.userId(),
                "name", pl.name(),
                "description", pl.description() == null ? "" : pl.description(),
                "items", pl.items().stream().map(it -> {
                    Map<String, Object> im = new LinkedHashMap<>();
                    im.put("libraryItemId", "PODCAST_EPISODE".equals(it.itemType()) ? it.podcastId() : it.itemId());
                    im.put("episodeId", "PODCAST_EPISODE".equals(it.itemType()) ? it.itemId() : null);
                    return im;
                }).toList()
        )).toList();
        return Map.of("results", results, "total", results.size());
    }

    @GetMapping("/items/{id}")
    public Map<String, Object> getItem(@PathVariable String id) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        WorksRecord work = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(id).and(securityScope.visibleWorksCondition(p)))
                .fetchOne();
        if (work != null) {
            return mapper.mapWorkItem(p, work, findPrimaryAudioFile(work.getId()), true);
        }
        PodcastsRecord pod = readDsl.selectFrom(Podcasts.PODCASTS)
                .where(Podcasts.PODCASTS.ID.eq(id)).fetchOne();
        if (pod != null) {
            requireAccessibleLibrary(p, pod.getLibraryId());
            return mapper.mapPodcastItem(p, pod, true);
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found");
    }

    @GetMapping("/items/{id}/cover")
    public ResponseEntity<Resource> itemCover(@PathVariable String id) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        Optional<Path> workCover = coverStorage.resolveCoverVariant(id, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.LG)
                .or(() -> coverStorage.resolveCoverVariant(id, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.LG));
        if (workCover.isPresent()) {
            fileResolver.assertWorkVisible(p, id);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .cacheControl(CacheControl.maxAge(Duration.ofHours(12)).cachePrivate())
                    .body(new FileSystemResource(workCover.get()));
        }
        Optional<Path> podCover = podcastService.resolveCoverFile(id);
        if (podCover.isPresent()) {
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .cacheControl(CacheControl.maxAge(Duration.ofHours(12)).cachePrivate())
                    .body(new FileSystemResource(podCover.get()));
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cover not found");
    }

    @GetMapping("/items/{id}/file/{ino}")
    public void streamItemFile(
            @PathVariable String id,
            @PathVariable String ino,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        // Check if this is a podcast episode (ino = episodeId)
        var ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(id))
                .and(PodcastEpisodes.PODCAST_EPISODES.ID.eq(ino))
                .fetchOne();
        if (ep != null && ep.getFilePath() != null) {
            Path file = Path.of(ep.getFilePath()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(file)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode file missing");
            audioStreamController.streamFileZeroCopy(file, ep.getEnclosureType() == null ? "audio/mpeg" : ep.getEnclosureType(), req, resp);
            return;
        }

        // Otherwise audiobook work track index
        fileResolver.assertWorkVisible(p, id);
        MediaFilesRecord mf = findPrimaryAudioFile(id);
        if (mf == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No audiobook file");
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForListen(p, mf.getId());
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        int idx = 0;
        try {
            idx = Integer.parseInt(ino);
        } catch (NumberFormatException ignored) {}
        if (idx < 0 || idx >= tracks.size()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Track not found");
        audioStreamController.streamFileZeroCopy(tracks.get(idx).path(), AudioCapabilityNegotiator.mimeTypeForFormat(mf.getFileType()), req, resp);
    }

    @GetMapping("/items/{id}/download")
    public void downloadItem(@PathVariable String id, HttpServletRequest req, HttpServletResponse resp) throws IOException {
        audioStreamController.downloadAudiobook(id, req, resp);
    }

    private LibrariesRecord requireAccessibleLibrary(YolkPrincipal p, String libraryId) {
        LibrariesRecord lib = readDsl.selectFrom(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.ID.eq(libraryId)).fetchOne();
        if (lib == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        if (!p.isAdmin() && !libraryService.resolveAccessibleLibraryIds(p).contains(libraryId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Library access denied");
        }
        return lib;
    }

    private MediaFilesRecord findPrimaryAudioFile(String workId) {
        return readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .limit(1).fetchOne();
    }
}
