package eu.pajonti.yolk.audio;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Dynamic FFmpeg HLS streaming session manager (REQ-09-01):
 * - Spawns bounded FFmpeg transcoding/remuxing into /config/cache/hls/{sessionId}/
 * - 6s MPEG-TS segments, -c:a copy when codec is HLS-compatible with automatic AAC fallback
 * - Supports dynamic seek (restarting FFmpeg at target timestamp & broadcasting WS STREAM_RESET)
 * - Automatic idle & shutdown cleanup of temporary HLS directories
 */
@Service
public class HlsStreamManager {

    private static final Logger log = LoggerFactory.getLogger(HlsStreamManager.class);

    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final RealtimeEventBus eventBus;
    private final Map<String, ActiveHlsStream> streams = new ConcurrentHashMap<>();
    private final Semaphore ffmpegSlots = new Semaphore(4, true);

    public HlsStreamManager(YolkProperties properties, SettingsRegistry settingsRegistry, RealtimeEventBus eventBus) {
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.eventBus = eventBus;
    }

    public static final class ActiveHlsStream {
        final String sessionId;
        final String userId;
        final List<Path> inputFiles;
        final boolean canCopyCodec;
        final Path workDir;
        volatile double startOffsetSeconds;
        volatile Process process;
        volatile Instant lastAccessedAt;

        ActiveHlsStream(String sessionId, String userId, List<Path> inputFiles, boolean canCopyCodec, Path workDir, double startOffsetSeconds) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.inputFiles = inputFiles;
            this.canCopyCodec = canCopyCodec;
            this.workDir = workDir;
            this.startOffsetSeconds = startOffsetSeconds;
            this.lastAccessedAt = Instant.now();
        }
    }

    public Path startStream(String sessionId, String userId, List<Path> inputFiles, boolean canCopyCodec, double startSeconds) {
        stopStream(sessionId);
        Path baseCache = Path.of(properties.configDir()).toAbsolutePath().normalize().resolve("cache/hls");
        Path workDir = baseCache.resolve(sanitizeId(sessionId)).normalize();
        if (!workDir.startsWith(baseCache)) {
            throw new IllegalArgumentException("Invalid HLS session id");
        }
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create HLS cache dir: " + e.getMessage(), e);
        }

        ActiveHlsStream stream = new ActiveHlsStream(sessionId, userId, inputFiles, canCopyCodec, workDir, Math.max(0.0, startSeconds));
        streams.put(sessionId, stream);
        launchFfmpeg(stream);
        waitForPlaylistReady(workDir.resolve("playlist.m3u8"), 12_000L);
        return workDir;
    }

    public double seekStream(String sessionId, double targetSeconds) {
        ActiveHlsStream existing = streams.get(sessionId);
        if (existing == null) {
            throw new IllegalArgumentException("No active HLS stream for session: " + sessionId);
        }
        double clamped = Math.max(0.0, targetSeconds);
        killProcess(existing);
        cleanDirContents(existing.workDir);
        existing.startOffsetSeconds = clamped;
        existing.lastAccessedAt = Instant.now();
        launchFfmpeg(existing);
        waitForPlaylistReady(existing.workDir.resolve("playlist.m3u8"), 12_000L);

        eventBus.sendToUser(existing.userId, "STREAM_RESET", Map.of(
                "sessionId", sessionId,
                "startTimeSeconds", clamped,
                "playlistUrl", "/api/v1/audio/hls/" + sessionId + "/playlist.m3u8"
        ));
        return clamped;
    }

    public Path resolveHlsAsset(String sessionId, String fileName) {
        if (fileName == null || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
            throw new IllegalArgumentException("Invalid HLS asset name");
        }
        ActiveHlsStream stream = streams.get(sessionId);
        if (stream == null) {
            return null;
        }
        stream.lastAccessedAt = Instant.now();
        Path asset = stream.workDir.resolve(fileName).normalize();
        if (!asset.startsWith(stream.workDir)) {
            throw new IllegalArgumentException("Invalid HLS asset path");
        }
        // Wait briefly if segment is still flushing from FFmpeg
        if (!Files.exists(asset)) {
            long deadline = System.currentTimeMillis() + 6_000L;
            while (!Files.exists(asset) && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        return Files.isRegularFile(asset) ? asset : null;
    }

    public boolean isOwnedBy(String sessionId, String userId) {
        ActiveHlsStream s = streams.get(sessionId);
        return s != null && s.userId.equals(userId);
    }

    public void stopStream(String sessionId) {
        ActiveHlsStream removed = streams.remove(sessionId);
        if (removed != null) {
            killProcess(removed);
            deleteRecursive(removed.workDir);
        }
    }

    @Scheduled(fixedDelay = 60_000)
    public void cleanupIdleStreams() {
        Instant cutoff = Instant.now().minusSeconds(1800); // 30m idle timeout
        for (var entry : streams.entrySet()) {
            if (entry.getValue().lastAccessedAt.isBefore(cutoff)) {
                stopStream(entry.getKey());
            }
        }
    }

    @PreDestroy
    public void shutdownAll() {
        for (String id : new ArrayList<>(streams.keySet())) {
            stopStream(id);
        }
    }

    private void launchFfmpeg(ActiveHlsStream stream) {
        int segSec = Math.clamp(settingsRegistry.getInt("audio.hls_segment_seconds"), 2, 30);
        int bitrateKbps = Math.clamp(settingsRegistry.getInt("audio.transcode_bitrate_kbps"), 32, 320);

        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-y");

        if (stream.startOffsetSeconds > 0.5) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.2f", stream.startOffsetSeconds));
        }

        if (stream.inputFiles.size() == 1) {
            cmd.add("-i");
            cmd.add(stream.inputFiles.getFirst().toAbsolutePath().toString());
        } else {
            Path concatList = stream.workDir.resolve("concat.txt");
            StringBuilder sb = new StringBuilder();
            for (Path p : stream.inputFiles) {
                String escaped = p.toAbsolutePath().toString().replace("'", "'\\''");
                sb.append("file '").append(escaped).append("'\n");
            }
            try {
                Files.writeString(concatList, sb.toString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot write FFmpeg concat list", e);
            }
            cmd.add("-f");
            cmd.add("concat");
            cmd.add("-safe");
            cmd.add("0");
            cmd.add("-i");
            cmd.add(concatList.toAbsolutePath().toString());
        }

        cmd.add("-vn");
        if (stream.canCopyCodec && stream.inputFiles.size() == 1) {
            cmd.add("-c:a");
            cmd.add("copy");
        } else {
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add(bitrateKbps + "k");
            cmd.add("-ac");
            cmd.add("2");
        }
        cmd.add("-f");
        cmd.add("hls");
        cmd.add("-hls_time");
        cmd.add(String.valueOf(segSec));
        cmd.add("-hls_list_size");
        cmd.add("0");
        cmd.add("-hls_playlist_type");
        cmd.add("vod");
        cmd.add("-hls_segment_filename");
        cmd.add(stream.workDir.resolve("seg_%05d.ts").toAbsolutePath().toString());
        cmd.add(stream.workDir.resolve("playlist.m3u8").toAbsolutePath().toString());

        Thread.ofVirtual().name("yolk-hls-" + stream.sessionId.substring(0, Math.min(8, stream.sessionId.length()))).start(() -> {
            boolean acquired = false;
            try {
                acquired = ffmpegSlots.tryAcquire(30, TimeUnit.SECONDS);
                if (!acquired) {
                    log.warn("Timed out waiting for FFmpeg slot for HLS session {}", stream.sessionId);
                    return;
                }
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                stream.process = proc;
                String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                int exit = proc.waitFor();
                if (exit != 0 && streams.containsKey(stream.sessionId)) {
                    log.warn("FFmpeg HLS process exited {} for session {}: {}", exit, stream.sessionId, output);
                }
            } catch (Exception e) {
                log.debug("HLS FFmpeg thread terminated for {}: {}", stream.sessionId, e.getMessage());
            } finally {
                if (acquired) ffmpegSlots.release();
            }
        });
    }

    private void waitForPlaylistReady(Path playlist, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (Files.isRegularFile(playlist) && Files.size(playlist) > 20) {
                    String text = Files.readString(playlist, StandardCharsets.UTF_8);
                    if (text.contains(".ts")) return;
                }
                Thread.sleep(100);
            } catch (Exception ignored) {
                break;
            }
        }
    }

    private static void killProcess(ActiveHlsStream stream) {
        Process p = stream.process;
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
        }
    }

    private static void cleanDirContents(Path dir) {
        try (var list = Files.list(dir)) {
            list.forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void deleteRecursive(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String sanitizeId(String id) {
        return id.replaceAll("[^A-Za-z0-9_-]", "");
    }
}
