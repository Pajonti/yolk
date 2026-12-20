package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.KoboSpanMaps;
import eu.pajonti.yolk.jooq.tables.MagicShelfCache;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Selective Cache Inspection & Maintenance Purge Tools (REQ-15-03).
 */
@RestController
@RequestMapping("/api/v1/system/caches")
@Tag(name = "System Ops", description = "Selective cache inspection and purge tools (/config/cache/* & SQLite caches)")
public class CacheMaintenanceController {

    public record CacheBucketInfo(
            String key,
            String label,
            long itemCount,
            long sizeBytes,
            String location
    ) {}

    public record PurgeCachesRequest(List<String> categories) {}

    public record PurgeCachesResult(
            List<String> purgedCategories,
            long itemsRemoved,
            long bytesFreed
    ) {}

    private final YolkProperties properties;
    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final GeoIpService geoIpService;
    private final AuditService audit;

    public CacheMaintenanceController(
            YolkProperties properties,
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            GeoIpService geoIpService,
            AuditService audit
    ) {
        this.properties = properties;
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.geoIpService = geoIpService;
        this.audit = audit;
    }

    @GetMapping
    @Operation(summary = "Inspect disk and SQLite cache buckets (KEPUB, HLS, Komga PDF, Series Mosaics, Magic Shelves, Kobo Span Maps)")
    public List<CacheBucketInfo> listCaches() {
        AuthContext.requireAdmin();
        Path cacheRoot = properties.configPath().resolve("cache");
        List<CacheBucketInfo> buckets = new ArrayList<>();
        buckets.add(inspectDir("kepub", "KEPUB Conversions Cache", cacheRoot.resolve("kepub")));
        buckets.add(inspectDir("hls", "Audio FFmpeg HLS Segments", cacheRoot.resolve("hls")));
        buckets.add(inspectDir("komga_pdf", "Komga PDF Rendered Pages", cacheRoot.resolve("komga-pdf")));
        buckets.add(inspectDir("series_mosaics", "Series Cover Mosaics", properties.configPath().resolve("covers").resolve("series")));

        Long msRows = readDsl.selectCount().from(MagicShelfCache.MAGIC_SHELF_CACHE).fetchOne(0, Long.class);
        buckets.add(new CacheBucketInfo("magic_shelves", "Magic Shelves Daily Cache", msRows == null ? 0L : msRows, 0L, "sqlite:magic_shelf_cache"));

        Long spanRows = readDsl.selectCount().from(KoboSpanMaps.KOBO_SPAN_MAPS).fetchOne(0, Long.class);
        buckets.add(new CacheBucketInfo("kobo_span_maps", "Kobo Span Maps Index", spanRows == null ? 0L : spanRows, 0L, "sqlite:kobo_span_maps"));

        return buckets;
    }

    @PostMapping("/purge")
    @Operation(summary = "Selectively purge one or more cache categories (or ALL)")
    public PurgeCachesResult purge(@RequestBody(required = false) PurgeCachesRequest req, HttpServletRequest http) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        Set<String> requested = new LinkedHashSet<>();
        if (req == null || req.categories() == null || req.categories().isEmpty()
                || req.categories().stream().anyMatch(c -> "ALL".equalsIgnoreCase(c))) {
            requested.addAll(List.of("kepub", "hls", "komga_pdf", "series_mosaics", "magic_shelves", "kobo_span_maps", "geoip"));
        } else {
            for (String c : req.categories()) {
                if (c != null && !c.isBlank()) requested.add(c.trim().toLowerCase(Locale.ROOT));
            }
        }

        Path cacheRoot = properties.configPath().resolve("cache");
        List<String> purged = new ArrayList<>();
        long removed = 0L;
        long freed = 0L;

        for (String cat : requested) {
            switch (cat) {
                case "kepub" -> {
                    long[] r = purgeDirectory(cacheRoot.resolve("kepub"));
                    removed += r[0]; freed += r[1]; purged.add(cat);
                }
                case "hls" -> {
                    long[] r = purgeDirectory(cacheRoot.resolve("hls"));
                    removed += r[0]; freed += r[1]; purged.add(cat);
                }
                case "komga_pdf" -> {
                    long[] r = purgeDirectory(cacheRoot.resolve("komga-pdf"));
                    removed += r[0]; freed += r[1]; purged.add(cat);
                }
                case "series_mosaics" -> {
                    long[] r = purgeDirectory(properties.configPath().resolve("covers").resolve("series"));
                    removed += r[0]; freed += r[1]; purged.add(cat);
                }
                case "magic_shelves" -> {
                    removed += writeDsl.deleteFrom(MagicShelfCache.MAGIC_SHELF_CACHE).execute();
                    purged.add(cat);
                }
                case "kobo_span_maps" -> {
                    removed += writeDsl.deleteFrom(KoboSpanMaps.KOBO_SPAN_MAPS).execute();
                    purged.add(cat);
                }
                case "geoip" -> {
                    geoIpService.clearCache();
                    purged.add(cat);
                }
                default -> {
                    // ignore unknown category
                }
            }
        }

        audit.record(AuditAction.CACHE_PURGED, "INFO", admin, "SYSTEM_CACHE", String.join(",", purged),
                http.getRemoteAddr(), http.getHeader("User-Agent"), Map.of(
                        "categories", purged,
                        "itemsRemoved", removed,
                        "bytesFreed", freed
                ));
        return new PurgeCachesResult(purged, removed, freed);
    }

    private CacheBucketInfo inspectDir(String key, String label, Path dir) {
        long count = 0L;
        long bytes = 0L;
        if (Files.isDirectory(dir)) {
            try (var walk = Files.walk(dir)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    count++;
                    try {
                        bytes += Files.size(p);
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return new CacheBucketInfo(key, label, count, bytes, dir.toString());
    }

    private long[] purgeDirectory(Path dir) {
        long items = 0L;
        long bytes = 0L;
        if (!Files.isDirectory(dir)) {
            return new long[]{0L, 0L};
        }
        try (var walk = Files.walk(dir)) {
            List<Path> paths = walk.filter(p -> !p.equals(dir)).sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    if (Files.isRegularFile(p)) {
                        bytes += Files.size(p);
                        items++;
                    }
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return new long[]{items, bytes};
    }
}
