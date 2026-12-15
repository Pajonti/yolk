package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Multi-source system health service with per-probe timeout budgets and in-flight deduplication
 * so a hung NFS/SMB mount can never stack server threads (Bindery pattern).
 */
@Service
public class SystemHealthService {

    public record DiskProbe(
            String name,
            String path,
            boolean exists,
            boolean readable,
            boolean writable,
            long freeBytes,
            long totalBytes,
            String status
    ) {}

    public record BinaryProbe(
            String name,
            boolean available,
            String version
    ) {}

    public record SystemHealthReport(
            String status,
            String version,
            String timestamp,
            long uptimeSeconds,
            String javaVersion,
            String storageMode,
            long heapUsedBytes,
            long heapMaxBytes,
            int activeWebSockets,
            boolean restorePending,
            Map<String, Object> database,
            List<DiskProbe> disks,
            List<BinaryProbe> binaries
    ) {}

    private static final long WARN_FREE_BYTES = 10L * 1024 * 1024 * 1024; // 10 GiB
    private static final long ERR_FREE_BYTES = 2L * 1024 * 1024 * 1024;   // 2 GiB

    private final DSLContext readDsl;
    private final YolkProperties properties;
    private final BackupService backupService;
    private final RealtimeEventBus realtimeEventBus;
    private final ConcurrentHashMap<String, CompletableFuture<DiskProbe>> inFlightDiskProbes = new ConcurrentHashMap<>();

    public SystemHealthService(
            @Qualifier("readDsl") DSLContext readDsl,
            YolkProperties properties,
            BackupService backupService,
            RealtimeEventBus realtimeEventBus
    ) {
        this.readDsl = readDsl;
        this.properties = properties;
        this.backupService = backupService;
        this.realtimeEventBus = realtimeEventBus;
    }

    public boolean isDatabaseReady() {
        try {
            Integer one = readDsl.fetchSingle("SELECT 1").get(0, Integer.class);
            return Integer.valueOf(1).equals(one);
        } catch (Exception e) {
            return false;
        }
    }

    public SystemHealthReport buildAdminHealthReport() {
        boolean dbReady = isDatabaseReady();
        Map<String, Object> dbInfo = new LinkedHashMap<>();
        dbInfo.put("ready", dbReady);
        dbInfo.put("path", properties.databasePath().toString());
        if (dbReady) {
            try {
                dbInfo.put("journalMode", readDsl.fetchSingle("PRAGMA journal_mode").get(0, String.class));
                dbInfo.put("foreignKeys", readDsl.fetchSingle("PRAGMA foreign_keys").get(0, Integer.class) == 1);
                dbInfo.put("sizeBytes", Files.exists(properties.databasePath()) ? Files.size(properties.databasePath()) : 0L);
            } catch (Exception e) {
                dbInfo.put("error", e.getMessage());
            }
        }

        List<DiskProbe> disks = List.of(
                probeDiskWithTimeout("config", properties.configPath()),
                probeDiskWithTimeout("libraries", Path.of(properties.librariesDir()).toAbsolutePath().normalize()),
                probeDiskWithTimeout("ingest", Path.of(properties.ingestDir()).toAbsolutePath().normalize()),
                probeDiskWithTimeout("downloads", Path.of(properties.downloadsDir()).toAbsolutePath().normalize())
        );

        List<BinaryProbe> binaries = List.of(
                probeBinary("ffmpeg", List.of("ffmpeg", "-version")),
                probeBinary("ffprobe", List.of("ffprobe", "-version")),
                probeBinary("kepubify", List.of("kepubify", "--version")),
                probeBinary("ebook-convert", List.of("ebook-convert", "--version")),
                probeBinary("ebook-polish", List.of("ebook-polish", "--version")),
                probeBinary("bsdtar", List.of("bsdtar", "--version")),
                probeBinary("7zz", List.of("7zz", "--help"))
        );

        boolean anyDiskError = disks.stream().anyMatch(d -> "ERROR".equals(d.status()));
        boolean anyDiskWarn = disks.stream().anyMatch(d -> "WARN".equals(d.status()));
        String overall = (!dbReady || anyDiskError) ? "DEGRADED" : (anyDiskWarn ? "WARN" : "OK");

        Runtime rt = Runtime.getRuntime();
        return new SystemHealthReport(
                overall,
                properties.version(),
                Instant.now().toString(),
                ManagementFactory.getRuntimeMXBean().getUptime() / 1000L,
                System.getProperty("java.version"),
                properties.storageMode().name(),
                rt.totalMemory() - rt.freeMemory(),
                rt.maxMemory(),
                realtimeEventBus.activeConnectionCount(),
                backupService.isRestorePending(),
                dbInfo,
                disks,
                binaries
        );
    }

    private DiskProbe probeDiskWithTimeout(String name, Path path) {
        CompletableFuture<DiskProbe> future = inFlightDiskProbes.computeIfAbsent(name, k ->
                CompletableFuture.supplyAsync(() -> probeDiskNow(name, path))
                        .whenComplete((res, ex) -> inFlightDiskProbes.remove(k))
        );
        try {
            return future.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            return new DiskProbe(name, path.toString(), false, false, false, 0, 0, "TIMEOUT");
        }
    }

    private DiskProbe probeDiskNow(String name, Path path) {
        boolean exists = Files.exists(path);
        boolean readable = exists && Files.isReadable(path);
        boolean writable = exists && Files.isWritable(path);
        if (!exists) {
            return new DiskProbe(name, path.toString(), false, false, false, 0, 0, "MISSING");
        }
        try {
            FileStore store = Files.getFileStore(path);
            long free = store.getUsableSpace();
            long total = Math.max(1, store.getTotalSpace());
            double pct = (double) free / total;
            String status = (free < ERR_FREE_BYTES && pct < 0.01) ? "ERROR"
                    : (free < WARN_FREE_BYTES && pct < 0.05) ? "WARN" : "OK";
            return new DiskProbe(name, path.toString(), true, readable, writable, free, total, status);
        } catch (Exception e) {
            return new DiskProbe(name, path.toString(), true, readable, writable, 0, 0, "WARN");
        }
    }

    private BinaryProbe probeBinary(String name, List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            String firstLine = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (firstLine.isEmpty() && !line.isBlank()) {
                        firstLine = line.trim();
                    }
                }
            }
            boolean finished = p.waitFor(2, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new BinaryProbe(name, false, "timeout");
            }
            return new BinaryProbe(name, p.exitValue() == 0, firstLine);
        } catch (Exception e) {
            return new BinaryProbe(name, false, null);
        }
    }
}
