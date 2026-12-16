package eu.pajonti.yolk.acquisition.clients;

import eu.pajonti.yolk.security.SsrfGuard;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Clean-room BitTorrent download client adapters:
 * - qBittorrent (Web API v2, SID cookie auth, tags, ratioLimit & seedingTimeLimit)
 * - Transmission (RPC 409 X-Transmission-Session-Id negotiation, hashString tracking)
 * - Deluge (JSON-RPC /json + Label plugin)
 */
public final class TorrentDownloadClientAdapters {

    private TorrentDownloadClientAdapters() {}

    @Component
    public static class QBittorrentClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Map<String, String> sidCache = new ConcurrentHashMap<>();

        public QBittorrentClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "QBITTORRENT"; }
        @Override public String protocol() { return "TORRENT"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                String sid = authenticate(config);
                String version = sendGet(config, "/api/v2/app/version", sid).trim();
                String savePath = null;
                try {
                    JsonNode prefs = objectMapper.readTree(sendGet(config, "/api/v2/app/preferences", sid));
                    savePath = prefs.path("save_path").asText(null);
                } catch (Exception ignored) {}
                return new ConnectionTestResult(true, version, savePath, List.of(), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                String sid = getOrLogin(config);
                Map<String, String> form = new LinkedHashMap<>();
                form.put("urls", req.downloadUrl());
                if (req.category() != null && !req.category().isBlank()) {
                    form.put("category", req.category());
                    form.put("tags", "yolk," + req.category());
                } else {
                    form.put("tags", "yolk");
                }
                if (req.seedRatioLimit() != null && req.seedRatioLimit() > 0) {
                    form.put("ratioLimit", String.valueOf(req.seedRatioLimit()));
                }
                if (req.seedTimeMinutes() != null && req.seedTimeMinutes() > 0) {
                    form.put("seedingTimeLimit", String.valueOf(req.seedTimeMinutes()));
                }
                String body = encodeForm(form);
                HttpResponse<String> resp = sendPostForm(config, "/api/v2/torrents/add", body, sid);
                if (resp.statusCode() == 403) {
                    sid = authenticate(config);
                    resp = sendPostForm(config, "/api/v2/torrents/add", body, sid);
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body().toLowerCase(Locale.ROOT).contains("fails")) {
                    throw new IllegalStateException("qBittorrent add failed: HTTP " + resp.statusCode() + " " + resp.body());
                }
                String hash = req.infoHash() != null && !req.infoHash().isBlank()
                        ? req.infoHash().toLowerCase(Locale.ROOT)
                        : extractMagnetHash(req.downloadUrl()).orElse(UUID.randomUUID().toString());
                return new EnqueueResult(hash, hash);
            } catch (Exception e) {
                throw new IllegalStateException("qBittorrent enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            try {
                String sid = getOrLogin(config);
                String path = "/api/v2/torrents/info"
                        + (categoryFilter != null && !categoryFilter.isBlank()
                        ? "?category=" + URLEncoder.encode(categoryFilter, StandardCharsets.UTF_8) : "");
                String json = sendGet(config, path, sid);
                JsonNode arr = objectMapper.readTree(json);
                List<RemoteDownload> out = new ArrayList<>();
                if (arr.isArray()) {
                    for (JsonNode t : arr) {
                        String hash = t.path("hash").asText("");
                        String state = t.path("state").asText("");
                        double progress = t.path("progress").asDouble(0.0) * 100.0;
                        String mapped = mapQbitState(state, progress);
                        String contentPath = t.path("content_path").asText("");
                        if (contentPath.isBlank()) contentPath = t.path("save_path").asText(null);
                        out.add(new RemoteDownload(
                                hash, hash.toLowerCase(Locale.ROOT), t.path("name").asText(),
                                t.path("category").asText(""), mapped, progress,
                                t.path("size").asLong(0L), contentPath,
                                "FAILED".equals(mapped) ? "qBittorrent state: " + state : null
                        ));
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("qBittorrent listDownloads failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                String sid = getOrLogin(config);
                String body = encodeForm(Map.of("hashes", externalId, "deleteFiles", String.valueOf(deleteFiles)));
                sendPostForm(config, "/api/v2/torrents/delete", body, sid);
            } catch (Exception ignored) {}
        }

        private String mapQbitState(String state, double progress) {
            String s = state == null ? "" : state.toLowerCase(Locale.ROOT);
            if (s.equals("error") || s.equals("missingfiles")) return "FAILED";
            if (s.equals("metadl") || s.equals("forcedmetadl")) return "METADATA_STALL";
            if (progress >= 99.9 || s.contains("up") || s.equals("uploading") || s.equals("stalledup") || s.equals("pausedup") || s.equals("stoppedup")) {
                return "COMPLETED";
            }
            if (s.contains("paused") || s.contains("stopped")) return "PAUSED";
            if (s.contains("queued")) return "QUEUED";
            return "DOWNLOADING";
        }

        private String getOrLogin(ClientConfig config) throws Exception {
            String cached = sidCache.get(config.id());
            return cached != null ? cached : authenticate(config);
        }

        private String authenticate(ClientConfig config) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + "/api/v2/auth/login");
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String body = encodeForm(Map.of(
                    "username", config.username() == null ? "" : config.username(),
                    "password", config.password() == null ? "" : config.password()
            ));
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || !resp.body().trim().equalsIgnoreCase("Ok.")) {
                throw new IllegalStateException("qBittorrent login rejected (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            String sid = resp.headers().allValues("Set-Cookie").stream()
                    .map(c -> c.split(";")[0].trim())
                    .filter(c -> c.startsWith("SID="))
                    .findFirst()
                    .orElse("");
            if (!sid.isBlank()) sidCache.put(config.id(), sid);
            return sid;
        }

        private String sendGet(ClientConfig config, String path, String sid) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + path);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET();
            if (sid != null && !sid.isBlank()) req.header("Cookie", sid);
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 403) {
                String freshSid = authenticate(config);
                HttpRequest.Builder retry = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET();
                if (!freshSid.isBlank()) retry.header("Cookie", freshSid);
                resp = httpClient.send(retry.build(), HttpResponse.BodyHandlers.ofString());
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("qBittorrent HTTP " + resp.statusCode());
            }
            return resp.body();
        }

        private HttpResponse<String> sendPostForm(ClientConfig config, String path, String formBody, String sid) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + path);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8));
            if (sid != null && !sid.isBlank()) req.header("Cookie", sid);
            return httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Component
    public static class TransmissionClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Map<String, String> sessionIds = new ConcurrentHashMap<>();

        public TransmissionClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "TRANSMISSION"; }
        @Override public String protocol() { return "TORRENT"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                JsonNode res = rpc(config, "session-get", Map.of());
                JsonNode args = res.path("arguments");
                return new ConnectionTestResult(true, args.path("version").asText("unknown"),
                        args.path("download-dir").asText(null), List.of(), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                Map<String, Object> args = new LinkedHashMap<>();
                args.put("filename", req.downloadUrl());
                if (req.category() != null && !req.category().isBlank()) {
                    args.put("labels", List.of("yolk", req.category()));
                }
                JsonNode res = rpc(config, "torrent-add", args);
                JsonNode added = res.path("arguments").has("torrent-added")
                        ? res.path("arguments").path("torrent-added")
                        : res.path("arguments").path("torrent-duplicate");
                String hash = added.path("hashString").asText("");
                if (hash.isBlank()) {
                    hash = req.infoHash() != null ? req.infoHash() : UUID.randomUUID().toString();
                }
                if (req.seedRatioLimit() != null && req.seedRatioLimit() > 0) {
                    rpc(config, "torrent-set", Map.of(
                            "ids", List.of(hash),
                            "seedRatioLimit", req.seedRatioLimit(),
                            "seedRatioMode", 1
                    ));
                }
                return new EnqueueResult(hash.toLowerCase(Locale.ROOT), hash.toLowerCase(Locale.ROOT));
            } catch (Exception e) {
                throw new IllegalStateException("Transmission enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            try {
                JsonNode res = rpc(config, "torrent-get", Map.of("fields", List.of(
                        "hashString", "name", "status", "percentDone", "totalSize", "downloadDir", "error", "errorString", "labels", "metadataPercentComplete"
                )));
                List<RemoteDownload> out = new ArrayList<>();
                JsonNode torrents = res.path("arguments").path("torrents");
                if (torrents.isArray()) {
                    for (JsonNode t : torrents) {
                        List<String> labels = new ArrayList<>();
                        t.path("labels").forEach(l -> labels.add(l.asText()));
                        if (categoryFilter != null && !categoryFilter.isBlank() && !labels.isEmpty() && !labels.contains(categoryFilter)) {
                            continue;
                        }
                        String hash = t.path("hashString").asText("").toLowerCase(Locale.ROOT);
                        int status = t.path("status").asInt(0);
                        int error = t.path("error").asInt(0);
                        double pct = t.path("percentDone").asDouble(0.0) * 100.0;
                        double metaPct = t.path("metadataPercentComplete").asDouble(1.0);
                        String mapped = error > 0 ? "FAILED"
                                : metaPct < 1.0 && status == 4 ? "METADATA_STALL"
                                : pct >= 99.9 || status == 5 || status == 6 ? "COMPLETED"
                                : status == 0 ? "PAUSED"
                                : status == 3 ? "QUEUED" : "DOWNLOADING";
                        String path = t.path("downloadDir").asText("") + "/" + t.path("name").asText("");
                        out.add(new RemoteDownload(hash, hash, t.path("name").asText(),
                                labels.isEmpty() ? "" : labels.getLast(), mapped, pct,
                                t.path("totalSize").asLong(0L), path,
                                error > 0 ? t.path("errorString").asText("Transmission error") : null));
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("Transmission listDownloads failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                rpc(config, "torrent-remove", Map.of("ids", List.of(externalId), "delete-local-data", deleteFiles));
            } catch (Exception ignored) {}
        }

        private JsonNode rpc(ClientConfig config, String method, Map<String, Object> arguments) throws Exception {
            String path = config.baseHttpUrl().endsWith("/rpc") ? config.baseHttpUrl() : config.baseHttpUrl() + "/transmission/rpc";
            URI uri = URI.create(path);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String payload = objectMapper.writeValueAsString(Map.of("method", method, "arguments", arguments));

            String sessId = sessionIds.getOrDefault(config.id(), "");
            HttpResponse<String> resp = sendRpc(uri, config, payload, sessId);
            if (resp.statusCode() == 409) {
                String newId = resp.headers().firstValue("X-Transmission-Session-Id").orElse("");
                if (!newId.isBlank()) {
                    sessionIds.put(config.id(), newId);
                    resp = sendRpc(uri, config, payload, newId);
                }
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Transmission HTTP " + resp.statusCode());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            if (!"success".equalsIgnoreCase(root.path("result").asText())) {
                throw new IllegalStateException("Transmission RPC error: " + root.path("result").asText());
            }
            return root;
        }

        private HttpResponse<String> sendRpc(URI uri, ClientConfig config, String payload, String sessionId) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (sessionId != null && !sessionId.isBlank()) req.header("X-Transmission-Session-Id", sessionId);
            if (config.username() != null && !config.username().isBlank()) {
                String auth = Base64.getEncoder().encodeToString(
                        (config.username() + ":" + (config.password() == null ? "" : config.password())).getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + auth);
            }
            return httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Component
    public static class DelugeClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Map<String, String> cookies = new ConcurrentHashMap<>();

        public DelugeClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "DELUGE"; }
        @Override public String protocol() { return "TORRENT"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                login(config);
                String ver = rpc(config, "daemon.info", List.of()).path("result").asText("deluge");
                String dlDir = rpc(config, "core.get_config_value", List.of("download_location")).path("result").asText(null);
                return new ConnectionTestResult(true, ver, dlDir, List.of(), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                ensureLoggedIn(config);
                Map<String, Object> opts = new LinkedHashMap<>();
                if (req.seedRatioLimit() != null && req.seedRatioLimit() > 0) {
                    opts.put("stop_at_ratio", true);
                    opts.put("stop_ratio", req.seedRatioLimit());
                }
                String method = req.downloadUrl().startsWith("magnet:") ? "core.add_torrent_magnet" : "core.add_torrent_url";
                String hash = rpc(config, method, List.of(req.downloadUrl(), opts)).path("result").asText("");
                if (hash.isBlank()) hash = req.infoHash() != null ? req.infoHash() : UUID.randomUUID().toString();
                if (req.category() != null && !req.category().isBlank()) {
                    try {
                        rpc(config, "label.add", List.of(req.category()));
                    } catch (Exception ignored) {}
                    try {
                        rpc(config, "label.set_torrent", List.of(hash, req.category()));
                    } catch (Exception ignored) {}
                }
                return new EnqueueResult(hash.toLowerCase(Locale.ROOT), hash.toLowerCase(Locale.ROOT));
            } catch (Exception e) {
                throw new IllegalStateException("Deluge enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            try {
                ensureLoggedIn(config);
                Map<String, Object> filter = (categoryFilter != null && !categoryFilter.isBlank())
                        ? Map.of("label", categoryFilter) : Map.of();
                JsonNode res = rpc(config, "core.get_torrents_status", List.of(
                        filter, List.of("hash", "name", "state", "progress", "total_size", "save_path", "label", "message")
                )).path("result");
                List<RemoteDownload> out = new ArrayList<>();
                if (res.isObject()) {
                    var fields = res.properties();
                    for (var entry : fields) {
                        JsonNode t = entry.getValue();
                        String hash = entry.getKey().toLowerCase(Locale.ROOT);
                        String state = t.path("state").asText("");
                        double pct = t.path("progress").asDouble(0.0);
                        String mapped = "Error".equalsIgnoreCase(state) ? "FAILED"
                                : pct >= 99.9 || "Seeding".equalsIgnoreCase(state) ? "COMPLETED"
                                : "Paused".equalsIgnoreCase(state) ? "PAUSED"
                                : "Queued".equalsIgnoreCase(state) ? "QUEUED" : "DOWNLOADING";
                        String path = t.path("save_path").asText("") + "/" + t.path("name").asText("");
                        out.add(new RemoteDownload(hash, hash, t.path("name").asText(), t.path("label").asText(""),
                                mapped, pct, t.path("total_size").asLong(0L), path,
                                "FAILED".equals(mapped) ? t.path("message").asText("Deluge error") : null));
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("Deluge listDownloads failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                ensureLoggedIn(config);
                rpc(config, "core.remove_torrent", List.of(externalId, deleteFiles));
            } catch (Exception ignored) {}
        }

        private void ensureLoggedIn(ClientConfig config) throws Exception {
            if (!cookies.containsKey(config.id())) login(config);
        }

        private void login(ClientConfig config) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + "/json");
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String payload = objectMapper.writeValueAsString(Map.of(
                    "id", 1, "method", "auth.login", "params", List.of(config.password() == null ? "" : config.password())
            ));
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = objectMapper.readTree(resp.body());
            if (!root.path("result").asBoolean(false)) {
                throw new IllegalStateException("Deluge authentication failed");
            }
            resp.headers().allValues("Set-Cookie").stream()
                    .map(c -> c.split(";")[0].trim())
                    .findFirst()
                    .ifPresent(c -> cookies.put(config.id(), c));
        }

        private JsonNode rpc(ClientConfig config, String method, List<Object> params) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + "/json");
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String payload = objectMapper.writeValueAsString(Map.of("id", 2, "method", method, "params", params));
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            String cookie = cookies.get(config.id());
            if (cookie != null) req.header("Cookie", cookie);
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Deluge HTTP " + resp.statusCode());
            }
            return objectMapper.readTree(resp.body());
        }
    }

    private static String encodeForm(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (var e : fields.entrySet()) {
            if (!sb.isEmpty()) sb.append("&");
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append("=")
                    .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static Optional<String> extractMagnetHash(String url) {
        if (url == null) return Optional.empty();
        var m = java.util.regex.Pattern.compile("(?i)btih:([a-f0-9]{40})").matcher(url);
        return m.find() ? Optional.of(m.group(1).toLowerCase(Locale.ROOT)) : Optional.empty();
    }
}
