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

/**
 * Clean-room Usenet download client adapters: SABnzbd (REST API) & NZBGet (JSON-RPC incl. UnRAR/7z check).
 */
public final class UsenetDownloadClientAdapters {

    private UsenetDownloadClientAdapters() {}

    @Component
    public static class SabnzbdClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        public SabnzbdClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "SABNZBD"; }
        @Override public String protocol() { return "USENET"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                JsonNode ver = callApi(config, "version", Map.of());
                String version = ver.path("version").asText("");
                if (version.isBlank()) {
                    return new ConnectionTestResult(false, null, null, List.of(), "Missing SABnzbd version");
                }
                String dlDir = null;
                try {
                    JsonNode cfg = callApi(config, "get_config", Map.of("section", "misc"));
                    dlDir = cfg.path("config").path("misc").path("complete_dir").asText(null);
                } catch (Exception ignored) {}
                return new ConnectionTestResult(true, version, dlDir, List.of(), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                Map<String, String> params = new LinkedHashMap<>();
                params.put("name", req.downloadUrl());
                if (req.title() != null && !req.title().isBlank()) params.put("nzbname", req.title());
                if (req.category() != null && !req.category().isBlank()) params.put("cat", req.category());
                JsonNode res = callApi(config, "addurl", params);
                if (!res.path("status").asBoolean(false)) {
                    throw new IllegalStateException("SABnzbd addurl failed: " + res.path("error").asText("unknown"));
                }
                String nzoId = res.path("nzo_ids").isArray() && !res.path("nzo_ids").isEmpty()
                        ? res.path("nzo_ids").get(0).asText()
                        : UUID.randomUUID().toString();
                return new EnqueueResult(nzoId, null);
            } catch (Exception e) {
                throw new IllegalStateException("SABnzbd enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            List<RemoteDownload> out = new ArrayList<>();
            try {
                JsonNode queue = callApi(config, "queue", Map.of());
                JsonNode slots = queue.path("queue").path("slots");
                if (slots.isArray()) {
                    for (JsonNode s : slots) {
                        String cat = s.path("cat").asText("");
                        if (categoryFilter != null && !categoryFilter.isBlank() && !categoryFilter.equalsIgnoreCase(cat)) continue;
                        String st = s.path("status").asText("Downloading");
                        String mapped = st.equalsIgnoreCase("Paused") ? "PAUSED"
                                : st.equalsIgnoreCase("Queued") ? "QUEUED" : "DOWNLOADING";
                        double pct = s.path("percentage").asDouble(0.0);
                        long sizeBytes = (long) (s.path("mb").asDouble(0.0) * 1024 * 1024);
                        out.add(new RemoteDownload(s.path("nzo_id").asText(), null, s.path("filename").asText(),
                                cat, mapped, pct, sizeBytes, null, null));
                    }
                }
                JsonNode hist = callApi(config, "history", Map.of("limit", "100"));
                JsonNode hSlots = hist.path("history").path("slots");
                if (hSlots.isArray()) {
                    for (JsonNode s : hSlots) {
                        String cat = s.path("category").asText("");
                        if (categoryFilter != null && !categoryFilter.isBlank() && !categoryFilter.equalsIgnoreCase(cat)) continue;
                        String st = s.path("status").asText("");
                        String mapped = "Completed".equalsIgnoreCase(st) ? "COMPLETED"
                                : "Failed".equalsIgnoreCase(st) ? "FAILED" : "DOWNLOADING";
                        long bytes = s.path("bytes").asLong(0L);
                        String path = s.path("storage").asText(null);
                        out.add(new RemoteDownload(s.path("nzo_id").asText(), null, s.path("name").asText(),
                                cat, mapped, "COMPLETED".equals(mapped) ? 100.0 : 0.0, bytes, path,
                                s.path("fail_message").asText(null)));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("SABnzbd listDownloads failed: " + e.getMessage(), e);
            }
            return out;
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                callApi(config, "queue", Map.of("name", "delete", "value", externalId, "del_files", deleteFiles ? "1" : "0"));
                callApi(config, "history", Map.of("name", "delete", "value", externalId, "del_files", deleteFiles ? "1" : "0"));
            } catch (Exception ignored) {}
        }

        private JsonNode callApi(ClientConfig config, String mode, Map<String, String> params) throws Exception {
            StringBuilder url = new StringBuilder(config.baseHttpUrl()).append("/api?output=json&mode=")
                    .append(URLEncoder.encode(mode, StandardCharsets.UTF_8));
            if (config.apiKey() != null && !config.apiKey().isBlank()) {
                url.append("&apikey=").append(URLEncoder.encode(config.apiKey(), StandardCharsets.UTF_8));
            }
            for (var e : params.entrySet()) {
                url.append("&").append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append("=").append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            URI uri = URI.create(url.toString());
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("SABnzbd HTTP " + resp.statusCode());
            }
            return objectMapper.readTree(resp.body());
        }
    }

    @Component
    public static class NzbgetClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        public NzbgetClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "NZBGET"; }
        @Override public String protocol() { return "USENET"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                String version = rpc(config, "version", List.of()).path("result").asText("");
                if (version.isBlank()) {
                    return new ConnectionTestResult(false, null, null, List.of(), "Empty NZBGet version");
                }
                List<String> warnings = new ArrayList<>();
                String dlDir = null;
                try {
                    JsonNode cfg = rpc(config, "config", List.of()).path("result");
                    boolean hasUnrar = false;
                    boolean hasSevenZip = false;
                    if (cfg.isArray()) {
                        for (JsonNode entry : cfg) {
                            String name = entry.path("Name").asText("");
                            String val = entry.path("Value").asText("");
                            if ("DestDir".equalsIgnoreCase(name) && !val.isBlank()) dlDir = val;
                            if ("UnrarCmd".equalsIgnoreCase(name) && !val.isBlank()) hasUnrar = true;
                            if ("SevenZipCmd".equalsIgnoreCase(name) && !val.isBlank()) hasSevenZip = true;
                        }
                    }
                    if (!hasUnrar) warnings.add("NZBGet UnrarCmd is not configured (RAR archives may fail to unpack)");
                    if (!hasSevenZip) warnings.add("NZBGet SevenZipCmd is not configured (7z archives may fail to unpack)");
                } catch (Exception ignored) {}
                return new ConnectionTestResult(true, version, dlDir, warnings, null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                String filename = (req.title() == null || req.title().isBlank() ? "yolk-release" : req.title()) + ".nzb";
                String cat = req.category() == null ? "" : req.category();
                JsonNode res = rpc(config, "append", List.of(
                        filename, req.downloadUrl(), cat, 0, false, false, "", 0, "SCORE", List.of()
                ));
                int nzbId = res.path("result").asInt(0);
                if (nzbId <= 0) throw new IllegalStateException("NZBGet append returned ID " + nzbId);
                return new EnqueueResult(String.valueOf(nzbId), null);
            } catch (Exception e) {
                throw new IllegalStateException("NZBGet enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            List<RemoteDownload> out = new ArrayList<>();
            try {
                JsonNode groups = rpc(config, "listgroups", List.of(0)).path("result");
                if (groups.isArray()) {
                    for (JsonNode g : groups) {
                        String cat = g.path("Category").asText("");
                        if (categoryFilter != null && !categoryFilter.isBlank() && !categoryFilter.equalsIgnoreCase(cat)) continue;
                        long totalMb = g.path("FileSizeMB").asLong(0);
                        long remMb = g.path("RemainingSizeMB").asLong(0);
                        double pct = totalMb > 0 ? Math.max(0, Math.min(100.0, ((totalMb - remMb) * 100.0) / totalMb)) : 0.0;
                        String st = g.path("Status").asText("DOWNLOADING");
                        String mapped = st.contains("PAUSED") ? "PAUSED" : st.contains("QUEUED") ? "QUEUED" : "DOWNLOADING";
                        out.add(new RemoteDownload(String.valueOf(g.path("NZBID").asInt()), null, g.path("NZBName").asText(),
                                cat, mapped, pct, totalMb * 1024L * 1024L, g.path("DestDir").asText(null), null));
                    }
                }
                JsonNode hist = rpc(config, "history", List.of(false)).path("result");
                if (hist.isArray()) {
                    for (JsonNode h : hist) {
                        String cat = h.path("Category").asText("");
                        if (categoryFilter != null && !categoryFilter.isBlank() && !categoryFilter.equalsIgnoreCase(cat)) continue;
                        String st = h.path("Status").asText("");
                        String mapped = st.startsWith("SUCCESS") ? "COMPLETED" : st.startsWith("FAILURE") ? "FAILED" : "DOWNLOADING";
                        long bytes = h.path("FileSizeMB").asLong(0) * 1024L * 1024L;
                        String path = h.path("FinalDir").asText("");
                        if (path.isBlank()) path = h.path("DestDir").asText(null);
                        out.add(new RemoteDownload(String.valueOf(h.path("NZBID").asInt()), null, h.path("Name").asText(),
                                cat, mapped, "COMPLETED".equals(mapped) ? 100.0 : 0.0, bytes, path,
                                "FAILED".equals(mapped) ? st : null));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("NZBGet listDownloads failed: " + e.getMessage(), e);
            }
            return out;
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                int id = Integer.parseInt(externalId);
                rpc(config, "editqueue", List.of("GroupFinalDelete", "", List.of(id)));
                rpc(config, "editqueue", List.of("HistoryFinalDelete", "", List.of(id)));
            } catch (Exception ignored) {}
        }

        private JsonNode rpc(ClientConfig config, String method, List<Object> params) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + "/jsonrpc");
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String payload = objectMapper.writeValueAsString(Map.of("version", "1.1", "method", method, "params", params, "id", 1));
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (config.username() != null && !config.username().isBlank()) {
                String auth = Base64.getEncoder().encodeToString(
                        (config.username() + ":" + (config.password() == null ? "" : config.password())).getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + auth);
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("NZBGet HTTP " + resp.statusCode());
            }
            return objectMapper.readTree(resp.body());
        }
    }
}
