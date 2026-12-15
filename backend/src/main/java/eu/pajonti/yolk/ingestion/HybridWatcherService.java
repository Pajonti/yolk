package eu.pajonti.yolk.ingestion;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.shared.FormatSniffer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hybrid disk watcher (REQ-02-01):
 * - Uses native WatchService in LOCAL mode and scheduled polling in NETWORK mode (NFS/SMB/Docker Desktop).
 * - Verifies 2-read file size/mtime stability to avoid ingesting incomplete downloads/copies.
 * - Accepts surgical external NAS webhook events via handleExternalWebhook().
 */
@Service
public class HybridWatcherService {

    private static final Logger log = LoggerFactory.getLogger(HybridWatcherService.class);

    public record WatcherNotification(String path, String eventType, String libraryId) {}

    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final LibraryScannerService scannerService;
    private final LibraryService libraryService;
    private final DSLContext readDsl;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<WatchKey, WatchedRoot> keys = new ConcurrentHashMap<>();
    private final Map<String, Long> lastPollEpochSec = new ConcurrentHashMap<>();
    private WatchService watchService;
    private ExecutorService watcherLoop;

    private record WatchedRoot(String libraryId, Path dir) {}

    public HybridWatcherService(
            YolkProperties properties,
            SettingsRegistry settingsRegistry,
            LibraryScannerService scannerService,
            LibraryService libraryService,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.scannerService = scannerService;
        this.libraryService = libraryService;
        this.readDsl = readDsl;
    }

    @PostConstruct
    void startIfLocal() {
        if (properties.storageMode() != YolkProperties.StorageMode.LOCAL) {
            log.info("HybridWatcher running in NETWORK polling mode");
            return;
        }
        try {
            watchService = FileSystems.getDefault().newWatchService();
            running.set(true);
            refreshWatchRegistrations();
            watcherLoop = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("yolk-fs-watcher").factory());
            watcherLoop.submit(this::pollWatchEvents);
        } catch (IOException e) {
            log.warn("Could not initialize WatchService, falling back to polling: {}", e.getMessage());
        }
    }

    @PreDestroy
    void stop() {
        running.set(false);
        if (watchService != null) {
            try {
                watchService.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
        if (watcherLoop != null) {
            watcherLoop.shutdownNow();
        }
    }

    public void refreshWatchRegistrations() {
        if (watchService == null || !running.get()) return;
        List<String> watchedLibIds = readDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.WATCH_ENABLED.eq(1))
                .fetchInto(String.class);
        for (String libId : watchedLibIds) {
            for (LibraryRootsRecord r : libraryService.listRoots(libId)) {
                Path rootPath = Path.of(r.getPath()).toAbsolutePath().normalize();
                if (Files.isDirectory(rootPath)) {
                    try {
                        WatchKey key = rootPath.register(
                                watchService,
                                StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_MODIFY
                        );
                        keys.put(key, new WatchedRoot(libId, rootPath));
                    } catch (IOException e) {
                        log.debug("Failed to watch root {}: {}", rootPath, e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * Polling sweep active in NETWORK mode (respecting storage.network_polling_seconds).
     */
    @Scheduled(fixedDelay = 5000)
    public void scheduledNetworkPoll() {
        if (properties.storageMode() != YolkProperties.StorageMode.NETWORK) {
            return;
        }
        int interval = Math.max(2, settingsRegistry.getInt("storage.network_polling_seconds"));
        long nowSec = System.currentTimeMillis() / 1000L;
        List<String> watchedLibIds = readDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .where(Libraries.LIBRARIES.WATCH_ENABLED.eq(1))
                .fetchInto(String.class);
        for (String libId : watchedLibIds) {
            long last = lastPollEpochSec.getOrDefault(libId, 0L);
            if (nowSec - last >= interval) {
                lastPollEpochSec.put(libId, nowSec);
                try {
                    scannerService.scanLibrarySync(libId, false, null);
                } catch (Exception e) {
                    log.debug("Network poll skipped for {}: {}", libId, e.getMessage());
                }
            }
        }
    }

    /**
     * External NAS webhook notification (Synology/TrueNAS/scripts) triggering surgical file ingest or rescan.
     */
    public Map<String, Object> handleExternalWebhook(WatcherNotification notification) {
        if (notification == null || notification.path() == null || notification.path().isBlank()) {
            throw new IllegalArgumentException("Webhook path is required");
        }
        Path target = Path.of(notification.path()).toAbsolutePath().normalize();
        String libId = notification.libraryId();
        if (libId == null || libId.isBlank()) {
            libId = findLibraryIdContaining(target);
        }
        if (libId == null) {
            return Map.of("handled", false, "reason", "No matching library root for path");
        }
        String evt = notification.eventType() == null ? "CREATED" : notification.eventType().toUpperCase();
        if ("DELETED".equals(evt) || "MOVED".equals(evt) || !Files.isRegularFile(target)) {
            scannerService.scanLibrarySync(libId, false, null);
            return Map.of("handled", true, "mode", "incremental_scan", "libraryId", libId);
        }
        if (!isFileStable(target, 2, 150)) {
            return Map.of("handled", false, "reason", "File still being written");
        }
        boolean ingested = scannerService.scanSingleFile(libId, target);
        return Map.of("handled", ingested, "mode", "single_file", "libraryId", libId);
    }

    public boolean isFileStable(Path file, int checks, long delayMs) {
        if (!Files.isRegularFile(file)) return false;
        String ext = FormatSniffer.extractExtension(file.getFileName().toString());
        if (LibraryScannerService.TEMP_EXTENSIONS.contains(ext)) return false;
        try {
            long prevSize = Files.size(file);
            long prevMtime = Files.getLastModifiedTime(file).toMillis();
            for (int i = 1; i < checks; i++) {
                Thread.sleep(delayMs);
                if (!Files.isRegularFile(file)) return false;
                long nextSize = Files.size(file);
                long nextMtime = Files.getLastModifiedTime(file).toMillis();
                if (nextSize != prevSize || nextMtime != prevMtime) {
                    return false;
                }
            }
            return prevSize > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void pollWatchEvents() {
        while (running.get()) {
            try {
                WatchKey key = watchService.take();
                WatchedRoot wr = keys.get(key);
                if (wr != null) {
                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.context() instanceof Path rel) {
                            Path full = wr.dir().resolve(rel);
                            if (Files.isRegularFile(full) && FormatSniffer.isSupportedExtension(full.getFileName().toString())) {
                                if (isFileStable(full, 2, 200)) {
                                    scannerService.scanSingleFile(wr.libraryId(), full);
                                }
                            }
                        }
                    }
                }
                if (!key.reset()) {
                    keys.remove(key);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (!running.get()) break;
                log.debug("WatchService loop notice: {}", e.getMessage());
            }
        }
    }

    private String findLibraryIdContaining(Path target) {
        List<LibraryRootsRecord> allRoots = readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS).fetch();
        for (LibraryRootsRecord r : allRoots) {
            Path rp = Path.of(r.getPath()).toAbsolutePath().normalize();
            if (target.startsWith(rp)) {
                return r.getLibraryId();
            }
        }
        return null;
    }
}
