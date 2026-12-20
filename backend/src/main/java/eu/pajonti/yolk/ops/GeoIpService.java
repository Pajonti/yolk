package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.security.SsrfGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opt-In GeoIP Country Resolver for Audit Logs (REQ-13-03):
 * - Strictly disabled by default (geoip.enabled=false)
 * - Pure-Java local IPv4 range/CIDR CSV resolver (DB-IP Lite format: startIp,endIp,countryCode or cidr,countryCode)
 * - Optional HTTPS remote resolver strictly validated through SsrfGuard.Policy.STRICT
 * - Never performs network calls for loopback, private LAN or link-local addresses.
 */
@Service
public class GeoIpService {

    private static final Logger log = LoggerFactory.getLogger(GeoIpService.class);
    private static final int MAX_CACHE = 4096;

    public record GeoLocation(String countryCode, String countryName) {}

    private record IpRange(long start, long end, String countryCode, String countryName) {}

    private final SettingsRegistry settings;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    private final ConcurrentHashMap<String, Optional<GeoLocation>> cache = new ConcurrentHashMap<>();
    private volatile String loadedPath = "";
    private volatile long loadedMtime = -1L;
    private volatile List<IpRange> loadedRanges = List.of();

    public GeoIpService(SettingsRegistry settings, SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
        this.settings = settings;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    public Optional<GeoLocation> lookup(String rawIp) {
        if (rawIp == null || rawIp.isBlank()) {
            return Optional.empty();
        }
        try {
            if (!settings.getBoolean("geoip.enabled")) {
                return Optional.empty();
            }
        } catch (Exception e) {
            return Optional.empty();
        }

        String ip = rawIp.trim();
        if (ip.contains(",")) {
            ip = ip.substring(0, ip.indexOf(',')).trim();
        }

        Optional<GeoLocation> cached = cache.get(ip);
        if (cached != null) {
            return cached;
        }

        Optional<GeoLocation> resolved = resolveUncached(ip);
        if (cache.size() >= MAX_CACHE) {
            cache.clear();
        }
        cache.put(ip, resolved);
        return resolved;
    }

    public void clearCache() {
        cache.clear();
        loadedMtime = -1L;
    }

    private Optional<GeoLocation> resolveUncached(String ip) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(ip);
        } catch (Exception e) {
            return Optional.empty();
        }
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) {
            return Optional.empty();
        }

        // 1. Local DB-IP Lite / CIDR CSV table
        if (addr instanceof Inet4Address ipv4) {
            long ipNum = ipv4ToLong(ipv4.getAddress());
            List<IpRange> ranges = loadLocalRangesIfNeeded();
            Optional<GeoLocation> localHit = binarySearchRange(ranges, ipNum);
            if (localHit.isPresent()) {
                return localHit;
            }
        }

        // 2. Optional HTTPS remote lookup strictly guarded by SsrfGuard.Policy.STRICT
        String remoteTpl = settings.getString("geoip.remote_url_template");
        if (remoteTpl != null && !remoteTpl.isBlank() && remoteTpl.contains("{ip}")) {
            try {
                URI uri = URI.create(remoteTpl.replace("{ip}", ip));
                if (!"https".equalsIgnoreCase(uri.getScheme())) {
                    return Optional.empty();
                }
                ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);
                String body = restClient.get().uri(uri).retrieve().body(String.class);
                if (body != null && !body.isBlank()) {
                    JsonNode node = objectMapper.readTree(body);
                    String code = firstText(node, "country_code", "countryCode", "country");
                    if (code != null && code.length() == 2) {
                        String upper = code.toUpperCase(Locale.ROOT);
                        String name = firstText(node, "country_name", "countryName");
                        return Optional.of(new GeoLocation(upper, name != null ? name : resolveCountryName(upper)));
                    }
                }
            } catch (Exception e) {
                log.debug("Optional remote GeoIP lookup skipped for {}: {}", ip, e.getMessage());
            }
        }
        return Optional.empty();
    }

    private List<IpRange> loadLocalRangesIfNeeded() {
        String configured = settings.getString("geoip.local_db_path");
        if (configured == null || configured.isBlank()) {
            return List.of();
        }
        Path p = Path.of(configured.trim());
        if (!Files.isRegularFile(p)) {
            return List.of();
        }
        try {
            long mtime = Files.getLastModifiedTime(p).toMillis();
            if (configured.equals(loadedPath) && mtime == loadedMtime) {
                return loadedRanges;
            }
            List<IpRange> parsed = new ArrayList<>();
            try (BufferedReader br = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                    String[] parts = trimmed.split(",");
                    if (parts.length >= 3 && parts[0].indexOf('/') < 0 && parts[0].indexOf('.') > 0 && parts[1].indexOf('.') > 0) {
                        // DB-IP Lite format: start_ip,end_ip,country_code
                        Long s = parseIpv4Long(parts[0]);
                        Long e = parseIpv4Long(parts[1]);
                        String cc = cleanCsvToken(parts[2]).toUpperCase(Locale.ROOT);
                        if (s != null && e != null && cc.length() == 2) {
                            String cn = parts.length >= 4 && !parts[3].isBlank() ? cleanCsvToken(parts[3]) : resolveCountryName(cc);
                            parsed.add(new IpRange(s, e, cc, cn));
                        }
                    } else if (parts.length >= 2 && parts[0].contains("/")) {
                        // CIDR format: 1.2.3.0/24,FR[,France]
                        String[] cidr = cleanCsvToken(parts[0]).split("/");
                        Long base = parseIpv4Long(cidr[0]);
                        if (base != null && cidr.length == 2) {
                            int prefix = Math.clamp(Integer.parseInt(cidr[1]), 0, 32);
                            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
                            long start = base & mask;
                            long end = start | (~mask & 0xFFFFFFFFL);
                            String cc = cleanCsvToken(parts[1]).toUpperCase(Locale.ROOT);
                            if (cc.length() == 2) {
                                String cn = parts.length >= 3 && !parts[2].isBlank() ? cleanCsvToken(parts[2]) : resolveCountryName(cc);
                                parsed.add(new IpRange(start, end, cc, cn));
                            }
                        }
                    }
                }
            }
            parsed.sort(Comparator.comparingLong(IpRange::start));
            loadedRanges = parsed;
            loadedPath = configured;
            loadedMtime = mtime;
            return parsed;
        } catch (Exception e) {
            log.warn("Failed to load local GeoIP CSV {}: {}", p, e.getMessage());
            return List.of();
        }
    }

    private Optional<GeoLocation> binarySearchRange(List<IpRange> ranges, long target) {
        int lo = 0, hi = ranges.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            IpRange r = ranges.get(mid);
            if (target < r.start()) {
                hi = mid - 1;
            } else if (target > r.end()) {
                lo = mid + 1;
            } else {
                return Optional.of(new GeoLocation(r.countryCode(), r.countryName()));
            }
        }
        return Optional.empty();
    }

    private Long parseIpv4Long(String raw) {
        try {
            String clean = cleanCsvToken(raw);
            String[] octs = clean.split("\\.");
            if (octs.length != 4) return null;
            long val = 0;
            for (String o : octs) {
                int n = Integer.parseInt(o);
                if (n < 0 || n > 255) return null;
                val = (val << 8) | n;
            }
            return val;
        } catch (Exception e) {
            return null;
        }
    }

    private long ipv4ToLong(byte[] b) {
        return ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
    }

    private String cleanCsvToken(String raw) {
        return raw == null ? "" : raw.trim().replaceAll("^\"|\"$", "");
    }

    private String resolveCountryName(String iso2) {
        String display = Locale.of("", iso2).getDisplayCountry(Locale.ENGLISH);
        return display == null || display.isBlank() ? iso2 : display;
    }

    private String firstText(JsonNode node, String... keys) {
        for (String k : keys) {
            if (node.has(k) && !node.path(k).asText("").isBlank()) {
                return node.path(k).asText("").trim();
            }
        }
        return null;
    }
}
