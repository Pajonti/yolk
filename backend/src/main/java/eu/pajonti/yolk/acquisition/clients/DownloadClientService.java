package eu.pajonti.yolk.acquisition.clients;

import eu.pajonti.yolk.jooq.tables.DownloadClients;
import eu.pajonti.yolk.jooq.tables.records.DownloadClientsRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.*;

@Service
public class DownloadClientService {

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final Map<String, DownloadClientAdapter> adapters = new HashMap<>();

    public DownloadClientService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            ObjectMapper objectMapper,
            AuditService auditService,
            List<DownloadClientAdapter> adapterBeans
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        for (DownloadClientAdapter adapter : adapterBeans) {
            adapters.put(adapter.clientType().toUpperCase(Locale.ROOT), adapter);
        }
    }

    public record DownloadClientView(
            String id,
            String name,
            String clientType,
            String protocol,
            String host,
            int port,
            boolean useSsl,
            String urlBase,
            String username,
            boolean hasPassword,
            boolean hasApiKey,
            String ebookCategory,
            String audiobookCategory,
            String comicCategory,
            boolean enableEbook,
            boolean enableAudiobook,
            boolean enableComic,
            boolean removeOnImport,
            int priority,
            List<DownloadClientAdapter.PathRemapRule> pathRemaps,
            boolean enabled,
            String lastHealthStatus,
            String lastHealthCheckedAt,
            String lastError
    ) {}

    public record UpsertDownloadClientInput(
            String name,
            String clientType,
            String host,
            Integer port,
            Boolean useSsl,
            String urlBase,
            String username,
            String password,
            String apiKey,
            String ebookCategory,
            String audiobookCategory,
            String comicCategory,
            Boolean enableEbook,
            Boolean enableAudiobook,
            Boolean enableComic,
            Boolean removeOnImport,
            Integer priority,
            List<DownloadClientAdapter.PathRemapRule> pathRemaps,
            Boolean enabled
    ) {}

    public List<DownloadClientView> listClients() {
        return readDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS)
                .orderBy(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY.asc(), DownloadClients.DOWNLOAD_CLIENTS.NAME.asc())
                .fetch(this::toView);
    }

    public DownloadClientAdapter.ClientConfig loadConfig(String clientId) {
        DownloadClientsRecord rec = readDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS)
                .where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(clientId))
                .fetchOne();
        if (rec == null) throw new IllegalArgumentException("Download client not found: " + clientId);
        return toConfig(rec);
    }

    public DownloadClientAdapter getAdapter(String clientType) {
        DownloadClientAdapter adapter = adapters.get(clientType.toUpperCase(Locale.ROOT));
        if (adapter == null) throw new IllegalArgumentException("Unsupported download client type: " + clientType);
        return adapter;
    }

    public Optional<DownloadClientAdapter.ClientConfig> selectClientForGrab(
            String preferredClientId, String protocol, String mediaSlot, boolean allowSlskd
    ) {
        if (preferredClientId != null && !preferredClientId.isBlank()) {
            DownloadClientsRecord exact = readDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS)
                    .where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(preferredClientId))
                    .and(DownloadClients.DOWNLOAD_CLIENTS.ENABLED.eq(1))
                    .fetchOne();
            if (exact != null && (allowSlskd || !"SLSKD".equalsIgnoreCase(exact.getClientType()))) {
                return Optional.of(toConfig(exact));
            }
        }
        String proto = protocol == null ? "TORRENT" : protocol.trim().toUpperCase(Locale.ROOT);
        List<DownloadClientsRecord> candidates = readDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS)
                .where(DownloadClients.DOWNLOAD_CLIENTS.ENABLED.eq(1))
                .and(DownloadClients.DOWNLOAD_CLIENTS.PROTOCOL.eq(proto))
                .orderBy(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY.asc())
                .fetch();
        for (DownloadClientsRecord c : candidates) {
            if (!allowSlskd && "SLSKD".equalsIgnoreCase(c.getClientType())) continue;
            if (!supportsSlot(c, mediaSlot)) continue;
            return Optional.of(toConfig(c));
        }
        return Optional.empty();
    }

    public List<DownloadClientAdapter.ClientConfig> listEnabledConfigs() {
        return readDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS)
                .where(DownloadClients.DOWNLOAD_CLIENTS.ENABLED.eq(1))
                .orderBy(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY.asc())
                .fetch(this::toConfig);
    }

    @Transactional
    public DownloadClientView createClient(UpsertDownloadClientInput input) {
        String type = normalizeClientType(input.clientType());
        DownloadClientAdapter adapter = getAdapter(type);
        String host = requireNonBlank(input.host(), "host");
        int port = input.port() == null ? defaultPort(type) : Math.clamp(input.port(), 1, 65535);
        boolean useSsl = Boolean.TRUE.equals(input.useSsl());
        validateClientEndpoint(host, port, useSsl);

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String encPass = notBlank(input.password()) ? crypto.encrypt(input.password()) : null;
        String encKey = notBlank(input.apiKey()) ? crypto.encrypt(input.apiKey().trim()) : null;

        writeDsl.insertInto(DownloadClients.DOWNLOAD_CLIENTS)
                .set(DownloadClients.DOWNLOAD_CLIENTS.ID, id)
                .set(DownloadClients.DOWNLOAD_CLIENTS.NAME, requireNonBlank(input.name(), "name"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.CLIENT_TYPE, type)
                .set(DownloadClients.DOWNLOAD_CLIENTS.PROTOCOL, adapter.protocol())
                .set(DownloadClients.DOWNLOAD_CLIENTS.HOST, host)
                .set(DownloadClients.DOWNLOAD_CLIENTS.PORT, port)
                .set(DownloadClients.DOWNLOAD_CLIENTS.USE_SSL, useSsl ? 1 : 0)
                .set(DownloadClients.DOWNLOAD_CLIENTS.URL_BASE, input.urlBase() == null ? "" : input.urlBase().trim())
                .set(DownloadClients.DOWNLOAD_CLIENTS.USERNAME, blankToNull(input.username()))
                .set(DownloadClients.DOWNLOAD_CLIENTS.PASSWORD_ENC, encPass)
                .set(DownloadClients.DOWNLOAD_CLIENTS.API_KEY_ENC, encKey)
                .set(DownloadClients.DOWNLOAD_CLIENTS.EBOOK_CATEGORY, orDefault(input.ebookCategory(), "yolk-ebooks"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.AUDIOBOOK_CATEGORY, orDefault(input.audiobookCategory(), "yolk-audiobooks"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.COMIC_CATEGORY, orDefault(input.comicCategory(), "yolk-comics"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_EBOOK, Boolean.FALSE.equals(input.enableEbook()) ? 0 : 1)
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_AUDIOBOOK, Boolean.FALSE.equals(input.enableAudiobook()) ? 0 : 1)
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_COMIC, Boolean.FALSE.equals(input.enableComic()) ? 0 : 1)
                .set(DownloadClients.DOWNLOAD_CLIENTS.REMOVE_ON_IMPORT, Boolean.TRUE.equals(input.removeOnImport()) ? 1 : 0)
                .set(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY, input.priority() == null ? 50 : Math.clamp(input.priority(), 1, 100))
                .set(DownloadClients.DOWNLOAD_CLIENTS.PATH_REMAP_JSON, writeJson(input.pathRemaps() == null ? List.of() : input.pathRemaps()))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLED, Boolean.FALSE.equals(input.enabled()) ? 0 : 1)
                .set(DownloadClients.DOWNLOAD_CLIENTS.LAST_HEALTH_STATUS, "UNKNOWN")
                .set(DownloadClients.DOWNLOAD_CLIENTS.CREATED_AT, now)
                .set(DownloadClients.DOWNLOAD_CLIENTS.UPDATED_AT, now)
                .execute();

        auditService.record(AuditAction.DOWNLOAD_CLIENT_CREATED, "INFO", AuthContext.current().orElse(null),
                "download_client", id, null, null, Map.of("name", input.name(), "type", type));
        return toView(writeDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS).where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public DownloadClientView updateClient(String id, UpsertDownloadClientInput input) {
        DownloadClientsRecord ex = writeDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS).where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id)).fetchOne();
        if (ex == null) throw new IllegalArgumentException("Download client not found");

        String type = input.clientType() == null ? ex.getClientType() : normalizeClientType(input.clientType());
        DownloadClientAdapter adapter = getAdapter(type);
        String host = input.host() == null ? ex.getHost() : requireNonBlank(input.host(), "host");
        int port = input.port() == null ? ex.getPort() : Math.clamp(input.port(), 1, 65535);
        boolean useSsl = input.useSsl() == null ? ex.getUseSsl() == 1 : input.useSsl();
        validateClientEndpoint(host, port, useSsl);

        String encPass = ex.getPasswordEnc();
        if (notBlank(input.password()) && !input.password().equals("••••••••")) {
            encPass = crypto.encrypt(input.password());
        }
        String encKey = ex.getApiKeyEnc();
        if (notBlank(input.apiKey()) && !input.apiKey().equals("••••••••")) {
            encKey = crypto.encrypt(input.apiKey().trim());
        }

        writeDsl.update(DownloadClients.DOWNLOAD_CLIENTS)
                .set(DownloadClients.DOWNLOAD_CLIENTS.NAME, input.name() == null ? ex.getName() : requireNonBlank(input.name(), "name"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.CLIENT_TYPE, type)
                .set(DownloadClients.DOWNLOAD_CLIENTS.PROTOCOL, adapter.protocol())
                .set(DownloadClients.DOWNLOAD_CLIENTS.HOST, host)
                .set(DownloadClients.DOWNLOAD_CLIENTS.PORT, port)
                .set(DownloadClients.DOWNLOAD_CLIENTS.USE_SSL, useSsl ? 1 : 0)
                .set(DownloadClients.DOWNLOAD_CLIENTS.URL_BASE, input.urlBase() == null ? ex.getUrlBase() : input.urlBase().trim())
                .set(DownloadClients.DOWNLOAD_CLIENTS.USERNAME, input.username() == null ? ex.getUsername() : blankToNull(input.username()))
                .set(DownloadClients.DOWNLOAD_CLIENTS.PASSWORD_ENC, encPass)
                .set(DownloadClients.DOWNLOAD_CLIENTS.API_KEY_ENC, encKey)
                .set(DownloadClients.DOWNLOAD_CLIENTS.EBOOK_CATEGORY, input.ebookCategory() == null ? ex.getEbookCategory() : orDefault(input.ebookCategory(), "yolk-ebooks"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.AUDIOBOOK_CATEGORY, input.audiobookCategory() == null ? ex.getAudiobookCategory() : orDefault(input.audiobookCategory(), "yolk-audiobooks"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.COMIC_CATEGORY, input.comicCategory() == null ? ex.getComicCategory() : orDefault(input.comicCategory(), "yolk-comics"))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_EBOOK, input.enableEbook() == null ? ex.getEnableEbook() : (input.enableEbook() ? 1 : 0))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_AUDIOBOOK, input.enableAudiobook() == null ? ex.getEnableAudiobook() : (input.enableAudiobook() ? 1 : 0))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLE_COMIC, input.enableComic() == null ? ex.getEnableComic() : (input.enableComic() ? 1 : 0))
                .set(DownloadClients.DOWNLOAD_CLIENTS.REMOVE_ON_IMPORT, input.removeOnImport() == null ? ex.getRemoveOnImport() : (input.removeOnImport() ? 1 : 0))
                .set(DownloadClients.DOWNLOAD_CLIENTS.PRIORITY, input.priority() == null ? ex.getPriority() : Math.clamp(input.priority(), 1, 100))
                .set(DownloadClients.DOWNLOAD_CLIENTS.PATH_REMAP_JSON, input.pathRemaps() == null ? ex.getPathRemapJson() : writeJson(input.pathRemaps()))
                .set(DownloadClients.DOWNLOAD_CLIENTS.ENABLED, input.enabled() == null ? ex.getEnabled() : (input.enabled() ? 1 : 0))
                .set(DownloadClients.DOWNLOAD_CLIENTS.UPDATED_AT, Instant.now().toString())
                .where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id))
                .execute();

        auditService.record(AuditAction.DOWNLOAD_CLIENT_UPDATED, "INFO", AuthContext.current().orElse(null),
                "download_client", id, null, null, Map.of("name", input.name() == null ? ex.getName() : input.name()));
        return toView(writeDsl.selectFrom(DownloadClients.DOWNLOAD_CLIENTS).where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteClient(String id) {
        writeDsl.deleteFrom(DownloadClients.DOWNLOAD_CLIENTS).where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id)).execute();
        auditService.record(AuditAction.DOWNLOAD_CLIENT_DELETED, "INFO", AuthContext.current().orElse(null),
                "download_client", id, null, null, Map.of());
    }

    @Transactional
    public DownloadClientAdapter.ConnectionTestResult testClient(String id) {
        DownloadClientAdapter.ClientConfig cfg = loadConfig(id);
        DownloadClientAdapter adapter = getAdapter(cfg.clientType());
        DownloadClientAdapter.ConnectionTestResult res = adapter.testConnection(cfg);
        String now = Instant.now().toString();
        writeDsl.update(DownloadClients.DOWNLOAD_CLIENTS)
                .set(DownloadClients.DOWNLOAD_CLIENTS.LAST_HEALTH_STATUS, res.ok() ? "HEALTHY" : "ERROR")
                .set(DownloadClients.DOWNLOAD_CLIENTS.LAST_HEALTH_CHECKED_AT, now)
                .set(DownloadClients.DOWNLOAD_CLIENTS.LAST_ERROR, res.ok() ? null : res.error())
                .set(DownloadClients.DOWNLOAD_CLIENTS.UPDATED_AT, now)
                .where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id))
                .execute();
        return res;
    }

    public List<DownloadClientAdapter.SlskdSearchResult> interactiveSlskdSearch(String clientId, String query) {
        DownloadClientAdapter.ClientConfig cfg = (clientId != null && !clientId.isBlank())
                ? loadConfig(clientId)
                : selectClientForGrab(null, "SOULSEEK", "EBOOK", true)
                .orElseThrow(() -> new IllegalStateException("No enabled slskd client configured"));
        DownloadClientAdapter adapter = getAdapter(cfg.clientType());
        if (!(adapter instanceof DownloadClientAdapter.SlskdSearchCapable slskd)) {
            throw new IllegalArgumentException("Selected client is not slskd");
        }
        return slskd.interactiveSearch(cfg, requireNonBlank(query, "query"));
    }

    private DownloadClientAdapter.ClientConfig toConfig(DownloadClientsRecord r) {
        return new DownloadClientAdapter.ClientConfig(
                r.getId(), r.getName(), r.getClientType(), r.getProtocol(),
                r.getHost(), r.getPort(), r.getUseSsl() == 1, r.getUrlBase(),
                r.getUsername(),
                r.getPasswordEnc() == null ? null : crypto.decrypt(r.getPasswordEnc()),
                r.getApiKeyEnc() == null ? null : crypto.decrypt(r.getApiKeyEnc()),
                r.getEbookCategory(), r.getAudiobookCategory(), r.getComicCategory(),
                r.getRemoveOnImport() == 1, readRemaps(r.getPathRemapJson())
        );
    }

    private DownloadClientView toView(DownloadClientsRecord r) {
        return new DownloadClientView(
                r.getId(), r.getName(), r.getClientType(), r.getProtocol(),
                r.getHost(), r.getPort(), r.getUseSsl() == 1, r.getUrlBase(),
                r.getUsername(), notBlank(r.getPasswordEnc()), notBlank(r.getApiKeyEnc()),
                r.getEbookCategory(), r.getAudiobookCategory(), r.getComicCategory(),
                r.getEnableEbook() == 1, r.getEnableAudiobook() == 1, r.getEnableComic() == 1,
                r.getRemoveOnImport() == 1, r.getPriority(), readRemaps(r.getPathRemapJson()),
                r.getEnabled() == 1, r.getLastHealthStatus(), r.getLastHealthCheckedAt(), r.getLastError()
        );
    }

    private boolean supportsSlot(DownloadClientsRecord c, String slot) {
        if ("AUDIOBOOK".equalsIgnoreCase(slot)) return c.getEnableAudiobook() == 1;
        if ("COMIC".equalsIgnoreCase(slot)) return c.getEnableComic() == 1;
        return c.getEnableEbook() == 1;
    }

    private void validateClientEndpoint(String host, int port, boolean useSsl) {
        String scheme = useSsl ? "https" : "http";
        ssrfGuard.validateUri(URI.create(scheme + "://" + host + ":" + port), SsrfGuard.Policy.SERVICE);
    }

    private String normalizeClientType(String raw) {
        String up = requireNonBlank(raw, "clientType").toUpperCase(Locale.ROOT);
        if (!adapters.containsKey(up)) {
            throw new IllegalArgumentException("Unsupported clientType: " + raw + ". Allowed: " + adapters.keySet());
        }
        return up;
    }

    private static int defaultPort(String type) {
        return switch (type) {
            case "SABNZBD" -> 8080;
            case "NZBGET" -> 6789;
            case "QBITTORRENT" -> 8080;
            case "TRANSMISSION" -> 9091;
            case "DELUGE" -> 8112;
            case "RTORRENT" -> 5000;
            case "SLSKD" -> 5030;
            default -> 8080;
        };
    }

    private List<DownloadClientAdapter.PathRemapRule> readRemaps(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
    private static String blankToNull(String s) { return notBlank(s) ? s.trim() : null; }
    private static String orDefault(String s, String def) { return notBlank(s) ? s.trim() : def; }
    private static String requireNonBlank(String s, String field) {
        if (!notBlank(s)) throw new IllegalArgumentException(field + " is required");
        return s.trim();
    }
}
