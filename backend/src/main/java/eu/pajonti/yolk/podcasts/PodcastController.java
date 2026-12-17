package eu.pajonti.yolk.podcasts;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/podcasts")
@Tag(name = "Podcasts", description = "Full podcast manager: iTunes 31-region directory, RSS/Podlove/OPML, cron auto-download, rolling retention and FFmpeg tagging")
public class PodcastController {

    private final PodcastService podcastService;
    private final ItunesDirectoryClient itunesClient;
    private final OpmlService opmlService;

    public PodcastController(
            PodcastService podcastService,
            ItunesDirectoryClient itunesClient,
            OpmlService opmlService
    ) {
        this.podcastService = podcastService;
        this.itunesClient = itunesClient;
        this.opmlService = opmlService;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "List subscribed podcasts (optionally filtered by libraryId or FTS5 search q)")
    public List<PodcastService.PodcastSummaryView> listPodcasts(
            @RequestParam(required = false) String libraryId,
            @RequestParam(required = false) String q
    ) {
        return podcastService.listPodcasts(AuthContext.current().orElseThrow(), libraryId, q);
    }

    @GetMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Get podcast details, episodes and user playback progress")
    public PodcastService.PodcastDetailView getPodcast(@PathVariable String id) {
        return podcastService.getPodcast(AuthContext.current().orElseThrow(), id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Subscribe to a podcast by RSS feed URL")
    public PodcastService.PodcastDetailView subscribe(@RequestBody PodcastService.SubscribePodcastRequest req) {
        return podcastService.subscribe(AuthContext.current().orElseThrow(), req);
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Update podcast settings (auto-download cron, retention, metadata)")
    public PodcastService.PodcastDetailView updatePodcast(
            @PathVariable String id,
            @RequestBody PodcastService.UpdatePodcastRequest req
    ) {
        return podcastService.updatePodcast(AuthContext.current().orElseThrow(), id, req);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_DELETE_BOOK', 'ROLE_ADMIN')")
    @Operation(summary = "Unsubscribe and delete a podcast (optionally deleting downloaded audio files)")
    public void deletePodcast(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean deleteFiles
    ) {
        podcastService.deletePodcast(AuthContext.current().orElseThrow(), id, deleteFiles);
    }

    @PostMapping("/{id}/check")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Fetch RSS feed and list remote episodes with alreadyDownloaded detection")
    public PodcastService.FeedCheckResult checkFeed(@PathVariable String id) {
        return podcastService.checkFeed(AuthContext.current().orElseThrow(), id);
    }

    @PostMapping("/{id}/episodes/download")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Download selected podcast episodes via serialized queue + FFmpeg -c:a copy tagging pipe")
    public PodcastService.DownloadBatchResult downloadEpisodes(
            @PathVariable String id,
            @RequestBody List<PodcastService.DownloadEpisodeInput> episodes
    ) {
        return podcastService.downloadEpisodes(AuthContext.current().orElseThrow(), id, episodes);
    }

    @PostMapping("/{id}/quick-match")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Quick Match locally dropped audio files in the podcast folder")
    public Map<String, Object> quickMatch(@PathVariable String id) {
        return podcastService.quickMatchLocalFiles(AuthContext.current().orElseThrow(), id);
    }

    @PostMapping("/{id}/episodes/batch")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Batch action on episodes (MARK_FINISHED, MARK_UNFINISHED, DELETE_DB_ONLY, DELETE_DISK_AND_DB)")
    public Map<String, Object> batchEpisodes(
            @PathVariable String id,
            @RequestBody PodcastService.BatchEpisodeActionRequest req
    ) {
        return podcastService.batchEpisodeAction(AuthContext.current().orElseThrow(), id, req);
    }

    @GetMapping("/{id}/episodes/download-zip")
    @PreAuthorize("hasAuthority('PERM_CAN_DOWNLOAD')")
    @Operation(summary = "Download selected or all downloaded episodes as uncompressed STORED ZIP")
    public void downloadEpisodesZip(
            @PathVariable String id,
            @RequestParam(required = false) List<String> episodeIds,
            HttpServletResponse resp
    ) throws IOException {
        podcastService.streamEpisodesZip(AuthContext.current().orElseThrow(), id, episodeIds, resp);
    }

    @GetMapping("/{id}/cover")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Serve locally cached podcast cover image")
    public ResponseEntity<Resource> cover(@PathVariable String id) {
        Path p = podcastService.resolveCoverFile(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Podcast cover not found"));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(12)).cachePrivate())
                .body(new FileSystemResource(p));
    }

    @GetMapping("/search/itunes")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Search iTunes / Apple Podcasts across 31 regions")
    public List<ItunesDirectoryClient.ItunesPodcastResult> searchItunes(
            @RequestParam String q,
            @RequestParam(defaultValue = "us") String region,
            @RequestParam(defaultValue = "15") int limit,
            @RequestParam(required = false) String libraryId
    ) {
        return itunesClient.search(q, region, limit, libraryId);
    }

    @GetMapping("/regions")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "List the 31 supported iTunes / Apple Podcasts regions")
    public List<String> regions() {
        return ItunesDirectoryClient.REGIONS;
    }

    @PostMapping(value = "/opml/preview", consumes = {MediaType.TEXT_XML_VALUE, MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_PLAIN_VALUE})
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Parse OPML XML and preview feeds before selective subscription")
    public List<OpmlService.OpmlFeedPreview> previewOpml(
            @RequestBody String opmlXml,
            @RequestParam(required = false) String libraryId
    ) throws Exception {
        return opmlService.parseOpml(opmlXml, libraryId);
    }

    @PostMapping("/opml/import")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_EDIT_METADATA', 'ROLE_ADMIN')")
    @Operation(summary = "Subscribe to selected feeds from OPML preview")
    public Map<String, Object> importOpml(@RequestBody PodcastService.OpmlImportRequest req) {
        return podcastService.importOpmlFeeds(AuthContext.current().orElseThrow(), req);
    }

    @GetMapping(value = "/opml/export", produces = "text/x-opml;charset=UTF-8")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Export podcast subscriptions as OPML 1.0 XML")
    public ResponseEntity<String> exportOpml(@RequestParam(required = false) String libraryId) {
        String xml = opmlService.exportOpml(libraryId, "Yolk Podcasts");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk-podcasts.opml\"")
                .body(xml);
    }

    @PostMapping("/sweep")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Manually trigger the mutualized auto-download & retention cron sweep")
    public PodcastService.SweepResult triggerSweep(@RequestParam(defaultValue = "true") boolean force) {
        return podcastService.runAutoDownloadSweep(force);
    }
}
