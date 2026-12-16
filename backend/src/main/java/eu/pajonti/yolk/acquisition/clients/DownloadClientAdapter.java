package eu.pajonti.yolk.acquisition.clients;

import java.util.List;
import java.util.Map;

/**
 * Unified contract implemented by all 7 clean-room Yolk download clients
 * (SABnzbd, NZBGet, qBittorrent, Transmission, Deluge, rTorrent HTTP/SCGI, slskd).
 */
public interface DownloadClientAdapter {

    String clientType();

    String protocol();

    ConnectionTestResult testConnection(ClientConfig config);

    EnqueueResult enqueue(ClientConfig config, EnqueueRequest request);

    List<RemoteDownload> listDownloads(ClientConfig config, String categoryFilter);

    void remove(ClientConfig config, String externalId, boolean deleteFiles);

    record PathRemapRule(String remotePrefix, String localPrefix) {}

    record ClientConfig(
            String id,
            String name,
            String clientType,
            String protocol,
            String host,
            int port,
            boolean useSsl,
            String urlBase,
            String username,
            String password,
            String apiKey,
            String ebookCategory,
            String audiobookCategory,
            String comicCategory,
            boolean removeOnImport,
            List<PathRemapRule> pathRemaps
    ) {
        public String baseHttpUrl() {
            String scheme = useSsl ? "https" : "http";
            String base = urlBase == null ? "" : urlBase.trim();
            if (!base.isEmpty() && !base.startsWith("/")) base = "/" + base;
            base = base.replaceAll("/+$", "");
            return scheme + "://" + host.trim() + ":" + port + base;
        }

        public String categoryForSlot(String mediaSlot) {
            if ("AUDIOBOOK".equalsIgnoreCase(mediaSlot)) return audiobookCategory;
            if ("COMIC".equalsIgnoreCase(mediaSlot)) return comicCategory;
            return ebookCategory;
        }
    }

    record ConnectionTestResult(
            boolean ok,
            String version,
            String remoteDownloadDir,
            List<String> warnings,
            String error
    ) {}

    record EnqueueRequest(
            String downloadUrl,
            String title,
            String infoHash,
            String category,
            Double seedRatioLimit,
            Integer seedTimeMinutes,
            String slskdUsername,
            List<SlskdTransferFile> slskdFiles
    ) {}

    record SlskdTransferFile(String filename, long sizeBytes) {}

    record EnqueueResult(String externalId, String infoHash) {}

    record RemoteDownload(
            String externalId,
            String infoHash,
            String title,
            String category,
            String remoteStatus,   // QUEUED | DOWNLOADING | COMPLETED | FAILED | PAUSED | METADATA_STALL
            double progressPercent,
            long sizeBytes,
            String contentPath,
            String errorMessage
    ) {}

    record SlskdSearchResult(
            String username,
            String filename,
            long sizeBytes,
            int bitRate,
            int freeUploadSlots,
            int queueLength,
            String extension
    ) {}

    /**
     * Optional capability implemented strictly by SlskdClientAdapter (interactive search only).
     */
    interface SlskdSearchCapable {
        List<SlskdSearchResult> interactiveSearch(ClientConfig config, String query);
    }

    static String applyPathRemap(String remotePath, List<PathRemapRule> remaps) {
        if (remotePath == null || remotePath.isBlank() || remaps == null || remaps.isEmpty()) {
            return remotePath;
        }
        String normalized = remotePath.replace('\\', '/');
        for (PathRemapRule rule : remaps) {
            if (rule.remotePrefix() == null || rule.remotePrefix().isBlank()) continue;
            String remote = rule.remotePrefix().replace('\\', '/').replaceAll("/+$", "");
            String local = (rule.localPrefix() == null ? "" : rule.localPrefix()).replace('\\', '/').replaceAll("/+$", "");
            if (normalized.equals(remote)) {
                return local;
            }
            if (normalized.startsWith(remote + "/")) {
                return local + normalized.substring(remote.length());
            }
        }
        return remotePath;
    }

    static String xmlEscape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    static Map<String, Object> safeMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> casted = (Map<String, Object>) m;
            return casted;
        }
        return Map.of();
    }
}
