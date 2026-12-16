package eu.pajonti.yolk.acquisition.clients;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.security.SsrfGuard;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Clean-room adapters for:
 * - rTorrent: supports BOTH HTTP XML-RPC and native TCP SCGI binary netstring framing (len:headers,body) with zero external libs.
 * - slskd (>= 0.26.0): strictly interactive search & manual grab only (never auto-grab), enforcing hard caps:
 *   5,000 search files / 200 transfer files / 10 GiB transfer bytes.
 */
public final class RTorrentAndSlskdAdapters {

    private RTorrentAndSlskdAdapters() {}

    @Component
    public static class RTorrentClientAdapter implements DownloadClientAdapter {
        private final SsrfGuard ssrfGuard;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        public RTorrentClientAdapter(SsrfGuard ssrfGuard) {
            this.ssrfGuard = ssrfGuard;
        }

        @Override public String clientType() { return "RTORRENT"; }
        @Override public String protocol() { return "TORRENT"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                String xmlResp = callXmlRpc(config, "system.client_version", List.of());
                String version = extractFirstXmlValue(xmlResp);
                if (version == null || version.isBlank()) {
                    return new ConnectionTestResult(false, null, null, List.of(), "Empty rTorrent version response");
                }
                String dir = null;
                try {
                    dir = extractFirstXmlValue(callXmlRpc(config, "directory.default", List.of()));
                } catch (Exception ignored) {}
                return new ConnectionTestResult(true, version, dir, List.of(), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            try {
                List<String> params = new ArrayList<>();
                params.add("");
                params.add(req.downloadUrl());
                if (req.category() != null && !req.category().isBlank()) {
                    params.add("d.custom1.set=" + req.category());
                }
                callXmlRpc(config, "load.start", params);
                String hash = req.infoHash() != null && !req.infoHash().isBlank()
                        ? req.infoHash().toLowerCase(Locale.ROOT)
                        : UUID.randomUUID().toString();
                return new EnqueueResult(hash, hash);
            } catch (Exception e) {
                throw new IllegalStateException("rTorrent enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            try {
                String xmlResp = callXmlRpc(config, "d.multicall2", List.of(
                        "", "main", "d.hash=", "d.name=", "d.custom1=", "d.complete=", "d.size_bytes=", "d.bytes_done=", "d.base_path=", "d.message="
                ));
                Document doc = XmlSafeParser.parseBytes(xmlResp.getBytes(StandardCharsets.UTF_8));
                List<RemoteDownload> out = new ArrayList<>();
                // Each torrent row is an <array><data> containing 8 <value> entries
                NodeList arrays = doc.getElementsByTagName("array");
                for (int i = 1; i < arrays.getLength(); i++) {
                    NodeList values = arrays.item(i).getChildNodes();
                    List<String> cols = new ArrayList<>();
                    collectDirectValues(arrays.item(i), cols);
                    if (cols.size() >= 7) {
                        String hash = cols.get(0).toLowerCase(Locale.ROOT);
                        String name = cols.get(1);
                        String label = cols.get(2);
                        if (categoryFilter != null && !categoryFilter.isBlank() && !categoryFilter.equalsIgnoreCase(label)) {
                            continue;
                        }
                        boolean complete = "1".equals(cols.get(3));
                        long size = parseLongSafe(cols.get(4));
                        long done = parseLongSafe(cols.get(5));
                        String basePath = cols.get(6);
                        String msg = cols.size() > 7 ? cols.get(7) : "";
                        double pct = complete ? 100.0 : (size > 0 ? Math.min(100.0, done * 100.0 / size) : 0.0);
                        String status = complete ? "COMPLETED" : (!msg.isBlank() && msg.toLowerCase(Locale.ROOT).contains("error") ? "FAILED" : "DOWNLOADING");
                        out.add(new RemoteDownload(hash, hash, name, label, status, pct, size, basePath, "FAILED".equals(status) ? msg : null));
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("rTorrent listDownloads failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            try {
                callXmlRpc(config, "d.erase", List.of(externalId.toUpperCase(Locale.ROOT)));
            } catch (Exception ignored) {}
        }

        public String callXmlRpc(ClientConfig config, String method, List<String> params) throws Exception {
            StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?><methodCall><methodName>")
                    .append(DownloadClientAdapter.xmlEscape(method))
                    .append("</methodName><params>");
            for (String p : params) {
                xml.append("<param><value><string>")
                        .append(DownloadClientAdapter.xmlEscape(p))
                        .append("</string></value></param>");
            }
            xml.append("</params></methodCall>");
            String body = xml.toString();

            // Use native TCP SCGI when urlBase starts with "scgi" (or is "scgi://")
            if (isScgiMode(config)) {
                return sendNativeScgi(config, body);
            }
            return sendHttpXmlRpc(config, body);
        }

        private boolean isScgiMode(ClientConfig config) {
            String u = config.urlBase() == null ? "" : config.urlBase().trim().toLowerCase(Locale.ROOT);
            return u.equals("scgi") || u.startsWith("scgi://") || u.startsWith("scgi:");
        }

        /**
         * Native SCGI 1.0 binary netstring framing over TCP: "<headerLen>:<headers>,<body>"
         * headers are NUL-delimited key\0value\0 pairs starting with CONTENT_LENGTH.
         */
        private String sendNativeScgi(ClientConfig config, String xmlBody) throws Exception {
            ssrfGuard.validateUri(URI.create("http://" + config.host() + ":" + config.port()), SsrfGuard.Policy.SERVICE);
            byte[] bodyBytes = xmlBody.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream hdr = new ByteArrayOutputStream();
            writeScgiHeader(hdr, "CONTENT_LENGTH", String.valueOf(bodyBytes.length));
            writeScgiHeader(hdr, "SCGI", "1");
            writeScgiHeader(hdr, "REQUEST_METHOD", "POST");
            writeScgiHeader(hdr, "REQUEST_URI", "/RPC2");
            byte[] hdrBytes = hdr.toByteArray();

            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write((hdrBytes.length + ":").getBytes(StandardCharsets.US_ASCII));
            frame.write(hdrBytes);
            frame.write(',');
            frame.write(bodyBytes);

            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(config.host(), config.port()), 10_000);
                socket.setSoTimeout(15_000);
                OutputStream out = socket.getOutputStream();
                out.write(frame.toByteArray());
                out.flush();
                socket.shutdownOutput();

                InputStream in = socket.getInputStream();
                String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                int split = raw.indexOf("\r\n\r\n");
                if (split >= 0) return raw.substring(split + 4);
                int lfSplit = raw.indexOf("\n\n");
                return lfSplit >= 0 ? raw.substring(lfSplit + 2) : raw;
            }
        }

        private void writeScgiHeader(ByteArrayOutputStream out, String key, String value) throws Exception {
            out.write(key.getBytes(StandardCharsets.US_ASCII));
            out.write(0);
            out.write(value.getBytes(StandardCharsets.US_ASCII));
            out.write(0);
        }

        private String sendHttpXmlRpc(ClientConfig config, String xmlBody) throws Exception {
            String base = config.baseHttpUrl();
            String url = (config.urlBase() == null || config.urlBase().isBlank()) ? base + "/RPC2" : base;
            URI uri = URI.create(url);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "text/xml")
                    .POST(HttpRequest.BodyPublishers.ofString(xmlBody, StandardCharsets.UTF_8));
            if (config.username() != null && !config.username().isBlank()) {
                String auth = Base64.getEncoder().encodeToString(
                        (config.username() + ":" + (config.password() == null ? "" : config.password())).getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + auth);
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("rTorrent XML-RPC HTTP " + resp.statusCode());
            }
            return resp.body();
        }

        private static String extractFirstXmlValue(String xml) throws Exception {
            Document doc = XmlSafeParser.parseBytes(xml.getBytes(StandardCharsets.UTF_8));
            NodeList vals = doc.getElementsByTagName("value");
            if (vals.getLength() == 0) return null;
            return vals.item(0).getTextContent().trim();
        }

        private static void collectDirectValues(org.w3c.dom.Node arrayNode, List<String> out) {
            NodeList children = arrayNode.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if ("data".equalsIgnoreCase(children.item(i).getNodeName())) {
                    NodeList dataChildren = children.item(i).getChildNodes();
                    for (int j = 0; j < dataChildren.getLength(); j++) {
                        if ("value".equalsIgnoreCase(dataChildren.item(j).getNodeName())) {
                            out.add(dataChildren.item(j).getTextContent().trim());
                        }
                    }
                }
            }
        }

        private static long parseLongSafe(String raw) {
            try { return Long.parseLong(raw.trim()); } catch (Exception e) { return 0L; }
        }
    }

    @Component
    public static class SlskdClientAdapter implements DownloadClientAdapter, DownloadClientAdapter.SlskdSearchCapable {
        public static final int MAX_SEARCH_FILES = 5_000;
        public static final int MAX_TRANSFER_FILES = 200;
        public static final long MAX_TRANSFER_BYTES = 10L * 1024L * 1024L * 1024L; // 10 GiB

        private final SsrfGuard ssrfGuard;
        private final ObjectMapper objectMapper;
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        public SlskdClientAdapter(SsrfGuard ssrfGuard, ObjectMapper objectMapper) {
            this.ssrfGuard = ssrfGuard;
            this.objectMapper = objectMapper;
        }

        @Override public String clientType() { return "SLSKD"; }
        @Override public String protocol() { return "SOULSEEK"; }

        @Override
        public ConnectionTestResult testConnection(ClientConfig config) {
            try {
                JsonNode app = getJson(config, "/api/v0/application");
                String version = app.path("version").path("current").asText("");
                if (version.isBlank()) version = app.path("version").asText("");
                if (version.isBlank()) {
                    return new ConnectionTestResult(false, null, null, List.of(), "Missing slskd version");
                }
                if (!isVersionAtLeast(version, 0, 26, 0)) {
                    return new ConnectionTestResult(false, version, null, List.of(),
                            "slskd version " + version + " is unsupported; minimum required is 0.26.0");
                }
                String dlDir = null;
                try {
                    JsonNode opts = getJson(config, "/api/v0/options");
                    dlDir = opts.path("directories").path("downloads").asText(null);
                } catch (Exception ignored) {}
                return new ConnectionTestResult(true, version, dlDir,
                        List.of("slskd is strictly interactive-only (auto-grab disabled, Content Check forced to BLOCK)"), null);
            } catch (Exception e) {
                return new ConnectionTestResult(false, null, null, List.of(), e.getMessage());
            }
        }

        @Override
        public List<SlskdSearchResult> interactiveSearch(ClientConfig config, String query) {
            try {
                String searchId = UUID.randomUUID().toString();
                postJson(config, "/api/v0/searches", Map.of(
                        "id", searchId,
                        "searchText", query,
                        "fileLimit", MAX_SEARCH_FILES,
                        "filterResponses", true
                ));

                JsonNode responses = getJson(config, "/api/v0/searches/" + searchId + "/responses");
                List<SlskdSearchResult> out = new ArrayList<>();
                if (responses.isArray()) {
                    outer:
                    for (JsonNode peer : responses) {
                        String user = peer.path("username").asText("");
                        int freeSlots = peer.path("freeUploadSlots").asInt(0);
                        int queueLen = peer.path("queueLength").asInt(0);
                        JsonNode files = peer.path("files");
                        if (files.isArray()) {
                            for (JsonNode f : files) {
                                if (out.size() >= MAX_SEARCH_FILES) break outer;
                                String fname = f.path("filename").asText("");
                                long size = f.path("size").asLong(0L);
                                int bitrate = f.path("bitRate").asInt(0);
                                String ext = fname.contains(".") ? fname.substring(fname.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
                                out.add(new SlskdSearchResult(user, fname, size, bitrate, freeSlots, queueLen, ext));
                            }
                        }
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("slskd interactive search failed: " + e.getMessage(), e);
            }
        }

        @Override
        public EnqueueResult enqueue(ClientConfig config, EnqueueRequest req) {
            List<SlskdTransferFile> files = req.slskdFiles() == null ? List.of() : req.slskdFiles();
            if (req.slskdUsername() == null || req.slskdUsername().isBlank() || files.isEmpty()) {
                throw new IllegalArgumentException("slskd enqueue requires username and explicit file list");
            }
            if (files.size() > MAX_TRANSFER_FILES) {
                throw new IllegalArgumentException("slskd transfer cap exceeded: max " + MAX_TRANSFER_FILES + " files allowed (got " + files.size() + ")");
            }
            long totalBytes = files.stream().mapToLong(f -> Math.max(0L, f.sizeBytes())).sum();
            if (totalBytes > MAX_TRANSFER_BYTES) {
                throw new IllegalArgumentException("slskd transfer cap exceeded: max 10 GiB allowed");
            }
            try {
                List<Map<String, Object>> payload = files.stream()
                        .map(f -> Map.<String, Object>of("filename", f.filename(), "size", f.sizeBytes()))
                        .toList();
                String encodedUser = URLEncoder.encode(req.slskdUsername(), StandardCharsets.UTF_8);
                postJson(config, "/api/v0/transfers/downloads/" + encodedUser, payload);
                String extId = req.slskdUsername() + ":" + files.getFirst().filename();
                return new EnqueueResult(extId, null);
            } catch (Exception e) {
                throw new IllegalStateException("slskd enqueue failed: " + e.getMessage(), e);
            }
        }

        @Override
        public List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter) {
            try {
                JsonNode users = getJson(config, "/api/v0/transfers/downloads");
                List<RemoteDownload> out = new ArrayList<>();
                if (users.isArray()) {
                    for (JsonNode u : users) {
                        String username = u.path("username").asText("");
                        JsonNode dirs = u.path("directories");
                        if (!dirs.isArray()) continue;
                        for (JsonNode d : dirs) {
                            JsonNode files = d.path("files");
                            if (!files.isArray()) continue;
                            for (JsonNode f : files) {
                                String fname = f.path("filename").asText("");
                                String state = f.path("state").asText("");
                                String mapped = state.contains("Completed, Succeeded") ? "COMPLETED"
                                        : state.contains("Errored") || state.contains("Rejected") || state.contains("Aborted") ? "FAILED"
                                        : state.contains("Queued") ? "QUEUED" : "DOWNLOADING";
                                double pct = f.path("percentComplete").asDouble(0.0);
                                long size = f.path("size").asLong(0L);
                                out.add(new RemoteDownload(username + ":" + fname, null, fname, "soulseek",
                                        mapped, pct, size, d.path("directory").asText(null),
                                        "FAILED".equals(mapped) ? state : null));
                            }
                        }
                    }
                }
                return out;
            } catch (Exception e) {
                throw new IllegalStateException("slskd listDownloads failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void remove(ClientConfig config, String externalId, boolean deleteFiles) {
            // slskd transfers are cleaned up on import or user dismissal
        }

        public static boolean isVersionAtLeast(String version, int minMajor, int minMinor, int minPatch) {
            String clean = version.replaceAll("^[^0-9]*", "").split("[-+ ]")[0];
            String[] parts = clean.split("\\.");
            try {
                int maj = parts.length > 0 ? Integer.parseInt(parts[0]) : 0;
                int min = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                int pat = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
                if (maj != minMajor) return maj > minMajor;
                if (min != minMinor) return min > minMinor;
                return pat >= minPatch;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        private JsonNode getJson(ClientConfig config, String path) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + path);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET();
            if (config.apiKey() != null && !config.apiKey().isBlank()) req.header("X-API-Key", config.apiKey());
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("slskd HTTP " + resp.statusCode());
            }
            return objectMapper.readTree(resp.body());
        }

        private void postJson(ClientConfig config, String path, Object payload) throws Exception {
            URI uri = URI.create(config.baseHttpUrl() + path);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (config.apiKey() != null && !config.apiKey().isBlank()) req.header("X-API-Key", config.apiKey());
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("slskd HTTP " + resp.statusCode() + " " + resp.body());
            }
        }
    }
}
