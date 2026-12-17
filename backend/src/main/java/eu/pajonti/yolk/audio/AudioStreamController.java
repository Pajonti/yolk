package eu.pajonti.yolk.audio;

import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.PodcastEpisodes;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RestController
@RequestMapping("/api/v1/audio")
@Tag(name = "Audio Streaming & Playback", description = "Zero-copy Byte-Range Direct Play, dynamic FFmpeg HLS, multi-track STORED ZIP download and cross-device sessions")
public class AudioStreamController {

    private final AudioPlaybackService playbackService;
    private final HlsStreamManager hlsStreamManager;
    private final ReaderFileResolver fileResolver;
    private final SettingsRegistry settingsRegistry;
    private final DSLContext readDsl;

    public AudioStreamController(
            AudioPlaybackService playbackService,
            HlsStreamManager hlsStreamManager,
            ReaderFileResolver fileResolver,
            SettingsRegistry settingsRegistry,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.playbackService = playbackService;
        this.hlsStreamManager = hlsStreamManager;
        this.fileResolver = fileResolver;
        this.settingsRegistry = settingsRegistry;
        this.readDsl = readDsl;
    }

    @PostMapping("/play/work/{workId}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Start Direct Play or HLS playback session for an audiobook work")
    public AudioPlaybackService.PlaybackSessionView playWork(
            @PathVariable String workId,
            @RequestBody(required = false) AudioPlaybackService.PlayRequest req
    ) {
        return playbackService.startWorkPlayback(AuthContext.current().orElseThrow(), workId, req);
    }

    @PostMapping("/play/episode/{episodeId}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Start playback session for a podcast episode")
    public AudioPlaybackService.PlaybackSessionView playEpisode(
            @PathVariable String episodeId,
            @RequestBody(required = false) AudioPlaybackService.PlayRequest req
    ) {
        return playbackService.startEpisodePlayback(AuthContext.current().orElseThrow(), episodeId, req);
    }

    @PostMapping("/sessions/{sessionId}/sync")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Sync playback progress and broadcast cross-device AUDIO_PROGRESS_SYNC")
    public Map<String, Object> syncSession(
            @PathVariable String sessionId,
            @RequestBody AudioPlaybackService.SyncProgressRequest req
    ) {
        return playbackService.syncSession(AuthContext.current().orElseThrow(), sessionId, req);
    }

    @PostMapping("/sessions/{sessionId}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Close playback session, record ConsumptionSession and cleanup HLS segments")
    public void closeSession(
            @PathVariable String sessionId,
            @RequestBody(required = false) AudioPlaybackService.SyncProgressRequest finalSync
    ) {
        playbackService.closeSession(AuthContext.current().orElseThrow(), sessionId, finalSync);
    }

    @PostMapping("/sessions/sync-local")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Reconcile offline listening sessions using updated_at timestamps")
    public Map<String, Integer> syncLocal(@RequestBody List<AudioPlaybackService.OfflineSessionItem> items) {
        return playbackService.syncLocalOfflineSessions(AuthContext.current().orElseThrow(), items);
    }

    @GetMapping("/works/{workId}/bookmarks")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "List timestamped audio bookmarks for a work")
    public List<AudioPlaybackService.AudioBookmarkView> listBookmarks(@PathVariable String workId) {
        return playbackService.listBookmarks(AuthContext.current().orElseThrow().userId(), workId);
    }

    @PostMapping("/works/{workId}/bookmarks")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Create an audio bookmark stored in unified notebook_entries")
    public AudioPlaybackService.AudioBookmarkView createBookmark(
            @PathVariable String workId,
            @RequestBody AudioPlaybackService.CreateBookmarkRequest req
    ) {
        return playbackService.createBookmark(AuthContext.current().orElseThrow(), workId, req);
    }

    @DeleteMapping("/bookmarks/{bookmarkId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Delete an audio bookmark")
    public void deleteBookmark(@PathVariable String bookmarkId) {
        playbackService.deleteBookmark(AuthContext.current().orElseThrow(), bookmarkId);
    }

    @PostMapping("/hls/{sessionId}/seek")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Dynamic FFmpeg HLS seek restarting stream at target seconds and broadcasting STREAM_RESET")
    public Map<String, Object> seekHls(@PathVariable String sessionId, @RequestParam double seconds) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        if (!hlsStreamManager.isOwnedBy(sessionId, p.userId()) && !p.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "HLS session does not belong to user");
        }
        double target = hlsStreamManager.seekStream(sessionId, seconds);
        return Map.of("sessionId", sessionId, "startTimeSeconds", target, "playlistUrl", "/api/v1/audio/hls/" + sessionId + "/playlist.m3u8");
    }

    @GetMapping("/hls/{sessionId}/{fileName}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Serve dynamic FFmpeg HLS playlist (.m3u8) or MPEG-TS segment (.ts)")
    public ResponseEntity<byte[]> serveHlsAsset(@PathVariable String sessionId, @PathVariable String fileName) throws IOException {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        if (!hlsStreamManager.isOwnedBy(sessionId, p.userId()) && !p.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Forbidden HLS session");
        }
        Path asset = hlsStreamManager.resolveHlsAsset(sessionId, fileName);
        if (asset == null) {
            return ResponseEntity.notFound().build();
        }
        String contentType = fileName.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp2t";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CACHE_CONTROL, fileName.endsWith(".m3u8") ? "no-cache" : "private, max-age=3600")
                .body(Files.readAllBytes(asset));
    }

    @GetMapping("/stream/{fileId}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Direct Play single-file audiobook stream (RFC 7233 Byte-Range zero-copy)")
    public void streamPrimary(
            @PathVariable String fileId,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForListen(AuthContext.current().orElseThrow(), fileId);
        streamFileZeroCopy(resolved.diskPath(), AudioCapabilityNegotiator.mimeTypeForFormat(resolved.file().getFileType()), req, resp);
    }

    @GetMapping("/stream/{fileId}/track/{trackIndex}")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Direct Play specific track of a multi-track audiobook folder (RFC 7233 Byte-Range)")
    public void streamTrack(
            @PathVariable String fileId,
            @PathVariable int trackIndex,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForListen(AuthContext.current().orElseThrow(), fileId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);
        if (trackIndex < 0 || trackIndex >= tracks.size()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Track index out of range");
        }
        Path trackPath = tracks.get(trackIndex).path();
        streamFileZeroCopy(trackPath, AudioCapabilityNegotiator.mimeTypeForFormat(resolved.file().getFileType()), req, resp);
    }

    @GetMapping("/episodes/{episodeId}/stream")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ')")
    @Operation(summary = "Direct Play downloaded podcast episode (RFC 7233 Byte-Range zero-copy)")
    public void streamEpisode(
            @PathVariable String episodeId,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        var ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(episodeId))
                .fetchOne();
        if (ep == null || ep.getFilePath() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Downloaded episode file not found");
        }
        Path p = Path.of(ep.getFilePath()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(p)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode file missing on disk");
        }
        String mime = ep.getEnclosureType() != null && !ep.getEnclosureType().isBlank() ? ep.getEnclosureType() : "audio/mpeg";
        streamFileZeroCopy(p, mime, req, resp);
    }

    @GetMapping("/download/work/{workId}")
    @PreAuthorize("hasAuthority('PERM_CAN_DOWNLOAD')")
    @Operation(summary = "Download audiobook: direct single file or on-the-fly uncompressed STORED ZIP for multi-track folders")
    public void downloadAudiobook(
            @PathVariable String workId,
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        YolkPrincipal principal = AuthContext.current().orElseThrow();
        if (!principal.has(Permission.CAN_DOWNLOAD)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_DOWNLOAD");
        }
        fileResolver.assertWorkVisible(principal, workId);
        String mfId = readDsl.select(MediaFiles.MEDIA_FILES.ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                .limit(1)
                .fetchOneInto(String.class);
        if (mfId == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No audiobook file for work");

        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForListen(principal, mfId);
        List<AudioPlaybackService.ResolvedTrack> tracks = playbackService.resolveAudiobookTracks(resolved);

        if (tracks.size() == 1) {
            Path p = tracks.getFirst().path();
            resp.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeName(p.getFileName().toString()) + "\"");
            streamFileZeroCopy(p, AudioCapabilityNegotiator.mimeTypeForFormat(resolved.file().getFileType()), req, resp);
            return;
        }

        // Multi-track uncompressed ZipEntry.STORED stream (zero temp files!)
        String zipName = safeName(resolved.work().getTitle()) + ".zip";
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType("application/zip");
        resp.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + zipName + "\"");

        try (ZipOutputStream zos = new ZipOutputStream(resp.getOutputStream())) {
            zos.setMethod(ZipOutputStream.STORED);
            for (AudioPlaybackService.ResolvedTrack tr : tracks) {
                Path p = tr.path();
                long size = Files.size(p);
                long crc = computeCrc32(p);
                ZipEntry entry = new ZipEntry(tr.fileName());
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(size);
                entry.setCompressedSize(size);
                entry.setCrc(crc);
                zos.putNextEntry(entry);
                Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }

    /**
     * Zero-copy HTTP Byte-Range (RFC 7233) streaming using FileChannel.transferTo, ETag & optional X-Accel-Redirect.
     */
    public void streamFileZeroCopy(Path file, String contentType, HttpServletRequest req, HttpServletResponse resp) throws IOException {
        long fileSize = Files.size(file);
        long lastModified = Files.getLastModifiedTime(file).toMillis();
        String etag = "\"" + fileSize + "-" + lastModified + "\"";

        String xAccelPrefix = settingsRegistry.getString("audio.x_accel_prefix");
        if (xAccelPrefix != null && !xAccelPrefix.isBlank()) {
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentType(contentType);
            resp.setHeader("X-Accel-Redirect", xAccelPrefix.replaceAll("/+$", "") + "/" + file.getFileName());
            resp.setHeader(HttpHeaders.ETAG, etag);
            return;
        }

        if (etag.equals(req.getHeader(HttpHeaders.IF_NONE_MATCH))) {
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }

        long start = 0;
        long end = fileSize - 1;
        boolean partial = false;

        String rangeHeader = req.getHeader(HttpHeaders.RANGE);
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String startPart = spec.substring(0, dash).trim();
                String endPart = spec.substring(dash + 1).trim();
                if (startPart.isEmpty() && !endPart.isEmpty()) {
                    long suffix = Long.parseLong(endPart);
                    start = Math.max(0, fileSize - suffix);
                } else {
                    start = Long.parseLong(startPart);
                    if (!endPart.isEmpty()) {
                        end = Math.min(fileSize - 1, Long.parseLong(endPart));
                    }
                }
                if (start > end || start >= fileSize) {
                    resp.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                    resp.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + fileSize);
                    return;
                }
                partial = true;
            }
        }

        long contentLength = (end - start) + 1;
        resp.setStatus(partial ? HttpServletResponse.SC_PARTIAL_CONTENT : HttpServletResponse.SC_OK);
        resp.setContentType(contentType);
        resp.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        resp.setHeader(HttpHeaders.ETAG, etag);
        resp.setHeader(HttpHeaders.CONTENT_LENGTH, String.valueOf(contentLength));
        if (partial) {
            resp.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + fileSize);
        }

        try (FileChannel fc = FileChannel.open(file, StandardOpenOption.READ)) {
            OutputStream out = resp.getOutputStream();
            var target = Channels.newChannel(out);
            long pos = start;
            long remaining = contentLength;
            while (remaining > 0) {
                long transferred = fc.transferTo(pos, Math.min(remaining, 1024 * 1024), target);
                if (transferred <= 0) break;
                pos += transferred;
                remaining -= transferred;
            }
        }
    }

    private static long computeCrc32(Path file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int r;
            while ((r = in.read(buf)) != -1) {
                crc.update(buf, 0, r);
            }
        }
        return crc.getValue();
    }

    private static String safeName(String s) {
        return s.replaceAll("[^A-Za-z0-9._ -]", "_");
    }
}
