package eu.pajonti.yolk.acquisition.search;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.jooq.tables.IndexerQueryCounts;
import eu.pajonti.yolk.jooq.tables.Indexers;
import eu.pajonti.yolk.jooq.tables.ProwlarrInstances;
import eu.pajonti.yolk.jooq.tables.records.IndexersRecord;
import eu.pajonti.yolk.jooq.tables.records.ProwlarrInstancesRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class IndexerService {

    private static final Logger log = LoggerFactory.getLogger(IndexerService.class);
    private static final int[] COOLDOWN_HOURS = {1, 3, 6, 12, 24};

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final HttpClient httpClient;

    public IndexerService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            ObjectMapper objectMapper,
            AuditService auditService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public record IndexerView(
            String id,
            String prowlarrInstanceId,
            Integer prowlarrIndexerId,
            String name,
            String protocol,
            String baseUrl,
            boolean hasApiKey,
            List<Integer> categories,
            boolean includeParentCategories,
            int priority,
            boolean enableRss,
            boolean enableAutomatic,
            boolean enableInteractive,
            boolean freeleechOnly,
            int dailyQueryLimit,
            int queriesUsed24h,
            Double seedRatioLimit,
            Integer seedTimeMinutes,
            String downloadClientId,
            int consecutiveFailures,
            String cooldownUntil,
            String lastError,
            boolean enabled
    ) {}

    public record UpsertIndexerInput(
            String name,
            String protocol,
            String baseUrl,
            String apiKey,
            List<Integer> categories,
            Boolean includeParentCategories,
            Integer priority,
            Boolean enableRss,
            Boolean enableAutomatic,
            Boolean enableInteractive,
            Boolean freeleechOnly,
            Integer dailyQueryLimit,
            Double seedRatioLimit,
            Integer seedTimeMinutes,
            String downloadClientId,
            Boolean enabled
    ) {}

    public record CapsTestResult(
            boolean ok,
            String serverTitle,
            List<Integer> supportedCategories,
            boolean supportsBookSearch,
            boolean supportsAudioSearch,
            String error
    ) {}

    public record ProwlarrView(
            String id,
            String name,
            String baseUrl,
            boolean syncEnabled,
            List<Integer> syncCategories,
            String lastSyncedAt,
            String lastError
    ) {}

    public record UpsertProwlarrInput(
            String name,
            String baseUrl,
            String apiKey,
            Boolean syncEnabled,
            List<Integer> syncCategories
    ) {}

    public record ProwlarrSyncResult(
            boolean ok,
            int imported,
            int updated,
            int removed,
            boolean antiWipeTriggered,
            String message
    ) {}

    public List<IndexerView> listIndexers() {
        List<IndexersRecord> recs = readDsl.selectFrom(Indexers.INDEXERS)
                .orderBy(Indexers.INDEXERS.PRIORITY.asc(), Indexers.INDEXERS.NAME.asc())
                .fetch();
        return recs.stream().map(r -> toIndexerView(r, countQueriesLast24h(readDsl, r.getId()))).toList();
    }

    public List<IndexersRecord> listActiveRecords(boolean automatic) {
        String now = Instant.now().toString();
        return readDsl.selectFrom(Indexers.INDEXERS)
                .where(Indexers.INDEXERS.ENABLED.eq(1))
                .and(automatic ? Indexers.INDEXERS.ENABLE_AUTOMATIC.eq(1) : Indexers.INDEXERS.ENABLE_INTERACTIVE.eq(1))
                .orderBy(Indexers.INDEXERS.PRIORITY.asc(), Indexers.INDEXERS.NAME.asc())
                .fetch()
                .stream()
                .filter(r -> r.getCooldownUntil() == null || r.getCooldownUntil().compareTo(now) <= 0)
                .toList();
    }

    public String decryptApiKey(IndexersRecord rec) {
        if (rec.getApiKeyEnc() == null || rec.getApiKeyEnc().isBlank()) return "";
        return crypto.decrypt(rec.getApiKeyEnc());
    }

    public List<Integer> resolveEffectiveCategories(IndexersRecord rec, String mediaSlot) {
        Set<Integer> cats = new LinkedHashSet<>(readIntList(rec.getCategoriesJson()));
        if (cats.isEmpty()) {
            if ("AUDIOBOOK".equalsIgnoreCase(mediaSlot)) {
                cats.add(3030);
                if (rec.getIncludeParentCategories() == 1) cats.add(3000);
            } else if ("COMIC".equalsIgnoreCase(mediaSlot)) {
                cats.add(7030);
                if (rec.getIncludeParentCategories() == 1) cats.add(7000);
            } else {
                cats.add(7020);
                if (rec.getIncludeParentCategories() == 1) cats.add(7000);
            }
        } else if (rec.getIncludeParentCategories() == 1) {
            List<Integer> parents = new ArrayList<>();
            for (Integer c : cats) {
                if (c >= 1000 && c < 100000) {
                    int parent = (c / 1000) * 1000;
                    if (parent > 0) parents.add(parent);
                }
            }
            cats.addAll(parents);
        }
        return new ArrayList<>(cats);
    }

    @Transactional
    public IndexerView createIndexer(UpsertIndexerInput input) {
        String baseUrl = validateUrl(input.baseUrl());
        String protocol = normalizeProtocol(input.protocol());
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String encKey = (input.apiKey() != null && !input.apiKey().isBlank()) ? crypto.encrypt(input.apiKey().trim()) : null;

        writeDsl.insertInto(Indexers.INDEXERS)
                .set(Indexers.INDEXERS.ID, id)
                .set(Indexers.INDEXERS.NAME, requireNonBlank(input.name(), "name"))
                .set(Indexers.INDEXERS.PROTOCOL, protocol)
                .set(Indexers.INDEXERS.BASE_URL, baseUrl)
                .set(Indexers.INDEXERS.API_KEY_ENC, encKey)
                .set(Indexers.INDEXERS.CATEGORIES_JSON, writeJson(cleanCategories(input.categories())))
                .set(Indexers.INDEXERS.INCLUDE_PARENT_CATEGORIES, Boolean.FALSE.equals(input.includeParentCategories()) ? 0 : 1)
                .set(Indexers.INDEXERS.PRIORITY, input.priority() == null ? 25 : Math.clamp(input.priority(), 1, 100))
                .set(Indexers.INDEXERS.ENABLE_RSS, Boolean.FALSE.equals(input.enableRss()) ? 0 : 1)
                .set(Indexers.INDEXERS.ENABLE_AUTOMATIC, Boolean.FALSE.equals(input.enableAutomatic()) ? 0 : 1)
                .set(Indexers.INDEXERS.ENABLE_INTERACTIVE, Boolean.FALSE.equals(input.enableInteractive()) ? 0 : 1)
                .set(Indexers.INDEXERS.FREELEECH_ONLY, Boolean.TRUE.equals(input.freeleechOnly()) ? 1 : 0)
                .set(Indexers.INDEXERS.DAILY_QUERY_LIMIT, input.dailyQueryLimit() == null ? 0 : Math.max(0, input.dailyQueryLimit()))
                .set(Indexers.INDEXERS.SEED_RATIO_LIMIT, input.seedRatioLimit())
                .set(Indexers.INDEXERS.SEED_TIME_MINUTES, input.seedTimeMinutes())
                .set(Indexers.INDEXERS.DOWNLOAD_CLIENT_ID, blankToNull(input.downloadClientId()))
                .set(Indexers.INDEXERS.CONSECUTIVE_FAILURES, 0)
                .set(Indexers.INDEXERS.ENABLED, Boolean.FALSE.equals(input.enabled()) ? 0 : 1)
                .set(Indexers.INDEXERS.CREATED_AT, now)
                .set(Indexers.INDEXERS.UPDATED_AT, now)
                .execute();

        auditService.record(AuditAction.INDEXER_CREATED, "INFO", AuthContext.current().orElse(null), "indexer", id, null, null, Map.of("name", input.name(), "protocol", protocol));
        IndexersRecord rec = writeDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(id)).fetchOne();
        return toIndexerView(rec, 0);
    }

    @Transactional
    public IndexerView updateIndexer(String id, UpsertIndexerInput input) {
        IndexersRecord existing = writeDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(id)).fetchOne();
        if (existing == null) throw new IllegalArgumentException("Indexer not found");

        String baseUrl = input.baseUrl() == null ? existing.getBaseUrl() : validateUrl(input.baseUrl());
        String protocol = input.protocol() == null ? existing.getProtocol() : normalizeProtocol(input.protocol());
        String encKey = existing.getApiKeyEnc();
        if (input.apiKey() != null && !input.apiKey().isBlank() && !input.apiKey().equals("••••••••")) {
            encKey = crypto.encrypt(input.apiKey().trim());
        }

        writeDsl.update(Indexers.INDEXERS)
                .set(Indexers.INDEXERS.NAME, input.name() == null ? existing.getName() : requireNonBlank(input.name(), "name"))
                .set(Indexers.INDEXERS.PROTOCOL, protocol)
                .set(Indexers.INDEXERS.BASE_URL, baseUrl)
                .set(Indexers.INDEXERS.API_KEY_ENC, encKey)
                .set(Indexers.INDEXERS.CATEGORIES_JSON, input.categories() == null ? existing.getCategoriesJson() : writeJson(cleanCategories(input.categories())))
                .set(Indexers.INDEXERS.INCLUDE_PARENT_CATEGORIES, input.includeParentCategories() == null ? existing.getIncludeParentCategories() : (input.includeParentCategories() ? 1 : 0))
                .set(Indexers.INDEXERS.PRIORITY, input.priority() == null ? existing.getPriority() : Math.clamp(input.priority(), 1, 100))
                .set(Indexers.INDEXERS.ENABLE_RSS, input.enableRss() == null ? existing.getEnableRss() : (input.enableRss() ? 1 : 0))
                .set(Indexers.INDEXERS.ENABLE_AUTOMATIC, input.enableAutomatic() == null ? existing.getEnableAutomatic() : (input.enableAutomatic() ? 1 : 0))
                .set(Indexers.INDEXERS.ENABLE_INTERACTIVE, input.enableInteractive() == null ? existing.getEnableInteractive() : (input.enableInteractive() ? 1 : 0))
                .set(Indexers.INDEXERS.FREELEECH_ONLY, input.freeleechOnly() == null ? existing.getFreeleechOnly() : (input.freeleechOnly() ? 1 : 0))
                .set(Indexers.INDEXERS.DAILY_QUERY_LIMIT, input.dailyQueryLimit() == null ? existing.getDailyQueryLimit() : Math.max(0, input.dailyQueryLimit()))
                .set(Indexers.INDEXERS.SEED_RATIO_LIMIT, input.seedRatioLimit() == null ? existing.getSeedRatioLimit() : input.seedRatioLimit())
                .set(Indexers.INDEXERS.SEED_TIME_MINUTES, input.seedTimeMinutes() == null ? existing.getSeedTimeMinutes() : input.seedTimeMinutes())
                .set(Indexers.INDEXERS.DOWNLOAD_CLIENT_ID, input.downloadClientId() == null ? existing.getDownloadClientId() : blankToNull(input.downloadClientId()))
                .set(Indexers.INDEXERS.ENABLED, input.enabled() == null ? existing.getEnabled() : (input.enabled() ? 1 : 0))
                .set(Indexers.INDEXERS.UPDATED_AT, Instant.now().toString())
                .where(Indexers.INDEXERS.ID.eq(id))
                .execute();

        auditService.record(AuditAction.INDEXER_UPDATED, "INFO", AuthContext.current().orElse(null), "indexer", id, null, null, Map.of("name", input.name() == null ? existing.getName() : input.name()));
        IndexersRecord rec = writeDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(id)).fetchOne();
        return toIndexerView(rec, countQueriesLast24h(writeDsl, id));
    }

    @Transactional
    public void deleteIndexer(String id) {
        writeDsl.deleteFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(id)).execute();
        auditService.record(AuditAction.INDEXER_DELETED, "INFO", AuthContext.current().orElse(null), "indexer", id, null, null, Map.of());
    }

    @Transactional
    public void resetCooldown(String id) {
        writeDsl.update(Indexers.INDEXERS)
                .set(Indexers.INDEXERS.CONSECUTIVE_FAILURES, 0)
                .set(Indexers.INDEXERS.COOLDOWN_UNTIL, (String) null)
                .set(Indexers.INDEXERS.LAST_ERROR, (String) null)
                .set(Indexers.INDEXERS.UPDATED_AT, Instant.now().toString())
                .where(Indexers.INDEXERS.ID.eq(id))
                .execute();
    }

    /**
     * Checks 24h rolling window quota and atomically records one query if permitted.
     */
    @Transactional
    public boolean tryConsumeQuota(String indexerId, String queryType) {
        IndexersRecord rec = writeDsl.selectFrom(Indexers.INDEXERS)
                .where(Indexers.INDEXERS.ID.eq(indexerId))
                .fetchOne();
        if (rec == null || rec.getEnabled() != 1) return false;

        String now = Instant.now().toString();
        if (rec.getCooldownUntil() != null && rec.getCooldownUntil().compareTo(now) > 0) {
            return false;
        }
        String cutoff = Instant.now().minus(24, ChronoUnit.HOURS).toString();
        writeDsl.deleteFrom(IndexerQueryCounts.INDEXER_QUERY_COUNTS)
                .where(IndexerQueryCounts.INDEXER_QUERY_COUNTS.INDEXER_ID.eq(indexerId))
                .and(IndexerQueryCounts.INDEXER_QUERY_COUNTS.QUERIED_AT.lt(cutoff))
                .execute();

        if (rec.getDailyQueryLimit() > 0) {
            int used = countQueriesLast24h(writeDsl, indexerId);
            if (used >= rec.getDailyQueryLimit()) {
                return false;
            }
        }
        writeDsl.insertInto(IndexerQueryCounts.INDEXER_QUERY_COUNTS)
                .set(IndexerQueryCounts.INDEXER_QUERY_COUNTS.INDEXER_ID, indexerId)
                .set(IndexerQueryCounts.INDEXER_QUERY_COUNTS.QUERY_TYPE, queryType)
                .set(IndexerQueryCounts.INDEXER_QUERY_COUNTS.QUERIED_AT, now)
                .execute();
        return true;
    }

    @Transactional
    public void recordSuccess(String indexerId) {
        writeDsl.update(Indexers.INDEXERS)
                .set(Indexers.INDEXERS.CONSECUTIVE_FAILURES, 0)
                .set(Indexers.INDEXERS.COOLDOWN_UNTIL, (String) null)
                .set(Indexers.INDEXERS.LAST_ERROR, (String) null)
                .set(Indexers.INDEXERS.UPDATED_AT, Instant.now().toString())
                .where(Indexers.INDEXERS.ID.eq(indexerId))
                .execute();
    }

    /**
     * Applies exponential cooldown escalation (1h -> 3h -> 6h -> 12h -> 24h) on HTTP 429 / 5xx / timeout.
     */
    @Transactional
    public Instant recordFailureWithCooldown(String indexerId, String errorMessage) {
        IndexersRecord rec = writeDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(indexerId)).fetchOne();
        if (rec == null) return Instant.now();
        int failures = rec.getConsecutiveFailures() + 1;
        int hours = COOLDOWN_HOURS[Math.min(failures - 1, COOLDOWN_HOURS.length - 1)];
        Instant until = Instant.now().plus(hours, ChronoUnit.HOURS);

        writeDsl.update(Indexers.INDEXERS)
                .set(Indexers.INDEXERS.CONSECUTIVE_FAILURES, failures)
                .set(Indexers.INDEXERS.COOLDOWN_UNTIL, until.toString())
                .set(Indexers.INDEXERS.LAST_ERROR, errorMessage == null ? "Indexer failure" : errorMessage.substring(0, Math.min(errorMessage.length(), 400)))
                .set(Indexers.INDEXERS.UPDATED_AT, Instant.now().toString())
                .where(Indexers.INDEXERS.ID.eq(indexerId))
                .execute();
        log.warn("Indexer '{}' put into {}h cooldown after {} consecutive failures: {}", rec.getName(), hours, failures, errorMessage);
        return until;
    }

    public CapsTestResult testIndexerCaps(String indexerId) {
        IndexersRecord rec = readDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(indexerId)).fetchOne();
        if (rec == null) throw new IllegalArgumentException("Indexer not found");
        String apiKey = decryptApiKey(rec);
        String sep = rec.getBaseUrl().contains("?") ? "&" : "?";
        String url = rec.getBaseUrl() + sep + "t=caps" + (apiKey.isBlank() ? "" : "&apikey=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8));
        try {
            URI uri = URI.create(url);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Yolk/1.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new CapsTestResult(false, null, List.of(), false, false, "HTTP " + resp.statusCode());
            }
            Document doc = XmlSafeParser.parseBytes(resp.body());
            String title = "";
            NodeList servers = doc.getElementsByTagName("server");
            if (servers.getLength() > 0 && servers.item(0) instanceof Element el) {
                title = el.getAttribute("title");
            }
            boolean bookSearch = false;
            NodeList bookNodes = doc.getElementsByTagName("book-search");
            if (bookNodes.getLength() > 0 && bookNodes.item(0) instanceof Element el) {
                bookSearch = "yes".equalsIgnoreCase(el.getAttribute("available"));
            }
            boolean audioSearch = false;
            NodeList audioNodes = doc.getElementsByTagName("audio-search");
            if (audioNodes.getLength() > 0 && audioNodes.item(0) instanceof Element el) {
                audioSearch = "yes".equalsIgnoreCase(el.getAttribute("available"));
            }
            Set<Integer> cats = new LinkedHashSet<>();
            NodeList catNodes = doc.getElementsByTagName("category");
            for (int i = 0; i < catNodes.getLength(); i++) {
                if (catNodes.item(i) instanceof Element el) {
                    parseIntOpt(el.getAttribute("id")).ifPresent(cats::add);
                }
            }
            NodeList subNodes = doc.getElementsByTagName("subcat");
            for (int i = 0; i < subNodes.getLength(); i++) {
                if (subNodes.item(i) instanceof Element el) {
                    parseIntOpt(el.getAttribute("id")).ifPresent(cats::add);
                }
            }
            recordSuccess(indexerId);
            return new CapsTestResult(true, title, new ArrayList<>(cats), bookSearch, audioSearch, null);
        } catch (Exception e) {
            return new CapsTestResult(false, null, List.of(), false, false, e.getMessage());
        }
    }

    // ==================== Prowlarr Management & Sync ====================

    public List<ProwlarrView> listProwlarrInstances() {
        return readDsl.selectFrom(ProwlarrInstances.PROWLARR_INSTANCES)
                .orderBy(ProwlarrInstances.PROWLARR_INSTANCES.NAME.asc())
                .fetch(this::toProwlarrView);
    }

    @Transactional
    public ProwlarrView createProwlarrInstance(UpsertProwlarrInput input) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String baseUrl = validateUrl(input.baseUrl()).replaceAll("/+$", "");
        String apiKey = requireNonBlank(input.apiKey(), "apiKey");
        writeDsl.insertInto(ProwlarrInstances.PROWLARR_INSTANCES)
                .set(ProwlarrInstances.PROWLARR_INSTANCES.ID, id)
                .set(ProwlarrInstances.PROWLARR_INSTANCES.NAME, requireNonBlank(input.name(), "name"))
                .set(ProwlarrInstances.PROWLARR_INSTANCES.BASE_URL, baseUrl)
                .set(ProwlarrInstances.PROWLARR_INSTANCES.API_KEY_ENC, crypto.encrypt(apiKey))
                .set(ProwlarrInstances.PROWLARR_INSTANCES.SYNC_ENABLED, Boolean.FALSE.equals(input.syncEnabled()) ? 0 : 1)
                .set(ProwlarrInstances.PROWLARR_INSTANCES.SYNC_CATEGORIES_JSON, writeJson(cleanCategories(input.syncCategories())))
                .set(ProwlarrInstances.PROWLARR_INSTANCES.CREATED_AT, now)
                .set(ProwlarrInstances.PROWLARR_INSTANCES.UPDATED_AT, now)
                .execute();
        return toProwlarrView(writeDsl.selectFrom(ProwlarrInstances.PROWLARR_INSTANCES).where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteProwlarrInstance(String id) {
        writeDsl.deleteFrom(ProwlarrInstances.PROWLARR_INSTANCES).where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(id)).execute();
    }

    /**
     * Pulls indexers from Prowlarr (/api/v1/indexer), retaining custom extended categories (100xxx e.g. MAM),
     * seed ratio/time limits, and applying an anti-wipe guard when Prowlarr returns 0 eligible indexers.
     */
    @Transactional
    public ProwlarrSyncResult syncProwlarr(String instanceId) {
        ProwlarrInstancesRecord inst = writeDsl.selectFrom(ProwlarrInstances.PROWLARR_INSTANCES)
                .where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(instanceId))
                .fetchOne();
        if (inst == null) throw new IllegalArgumentException("Prowlarr instance not found");

        String apiKey = crypto.decrypt(inst.getApiKeyEnc());
        String url = inst.getBaseUrl() + "/api/v1/indexer";
        try {
            URI uri = URI.create(url);
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("X-Api-Key", apiKey)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Prowlarr HTTP " + resp.statusCode());
            }

            JsonNode root = objectMapper.readTree(resp.body());
            if (!root.isArray()) {
                throw new IllegalStateException("Unexpected Prowlarr response payload");
            }

            Set<Integer> allowedBaseCats = new HashSet<>(readIntList(inst.getSyncCategoriesJson()));
            List<ParsedProwlarrIndexer> remoteIndexers = new ArrayList<>();
            for (JsonNode node : root) {
                if (!node.path("enable").asBoolean(true)) continue;
                int pid = node.path("id").asInt(-1);
                if (pid < 0) continue;
                String name = node.path("name").asText("Prowlarr #" + pid);
                String protoRaw = node.path("protocol").asText("torrent").toLowerCase(Locale.ROOT);
                String protocol = protoRaw.contains("usenet") ? "NEWZNAB" : "TORZNAB";
                int priority = Math.clamp(node.path("priority").asInt(25), 1, 100);

                // Keep matching standard book/audio/comic categories AND all extended 100xxx tracker categories (e.g., MAM)
                List<Integer> matchedCats = new ArrayList<>();
                JsonNode caps = node.path("capabilities").path("categories");
                if (caps.isArray()) {
                    for (JsonNode cat : caps) {
                        collectMatchingCategories(cat, allowedBaseCats, matchedCats);
                    }
                }
                if (matchedCats.isEmpty()) {
                    continue;
                }

                Double seedRatio = extractFieldDouble(node, "seedCriteria.seedRatio");
                Integer seedTime = extractFieldInt(node, "seedCriteria.seedTime");
                String proxyUrl = inst.getBaseUrl() + "/" + pid + "/api";
                remoteIndexers.add(new ParsedProwlarrIndexer(pid, name, protocol, proxyUrl, priority, matchedCats, seedRatio, seedTime));
            }

            // Anti-wipe guard: if Prowlarr returns 0 eligible indexers while we already have synced indexers, abort deletion!
            List<IndexersRecord> existing = writeDsl.selectFrom(Indexers.INDEXERS)
                    .where(Indexers.INDEXERS.PROWLARR_INSTANCE_ID.eq(instanceId))
                    .fetch();
            if (remoteIndexers.isEmpty() && !existing.isEmpty()) {
                String msg = "Anti-wipe guard: Prowlarr returned 0 matching indexers; kept " + existing.size() + " existing synced indexers untouched.";
                writeDsl.update(ProwlarrInstances.PROWLARR_INSTANCES)
                        .set(ProwlarrInstances.PROWLARR_INSTANCES.LAST_ERROR, msg)
                        .set(ProwlarrInstances.PROWLARR_INSTANCES.UPDATED_AT, Instant.now().toString())
                        .where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(instanceId))
                        .execute();
                log.warn(msg);
                return new ProwlarrSyncResult(false, 0, 0, 0, true, msg);
            }

            Map<Integer, IndexersRecord> byProwlarrId = new HashMap<>();
            for (IndexersRecord ex : existing) {
                if (ex.getProwlarrIndexerId() != null) byProwlarrId.put(ex.getProwlarrIndexerId(), ex);
            }

            int imported = 0;
            int updated = 0;
            Set<Integer> seenIds = new HashSet<>();
            String now = Instant.now().toString();

            for (ParsedProwlarrIndexer remote : remoteIndexers) {
                seenIds.add(remote.prowlarrId());
                IndexersRecord match = byProwlarrId.get(remote.prowlarrId());
                if (match == null) {
                    writeDsl.insertInto(Indexers.INDEXERS)
                            .set(Indexers.INDEXERS.ID, UUID.randomUUID().toString())
                            .set(Indexers.INDEXERS.PROWLARR_INSTANCE_ID, instanceId)
                            .set(Indexers.INDEXERS.PROWLARR_INDEXER_ID, remote.prowlarrId())
                            .set(Indexers.INDEXERS.NAME, remote.name())
                            .set(Indexers.INDEXERS.PROTOCOL, remote.protocol())
                            .set(Indexers.INDEXERS.BASE_URL, remote.proxyUrl())
                            .set(Indexers.INDEXERS.API_KEY_ENC, inst.getApiKeyEnc())
                            .set(Indexers.INDEXERS.CATEGORIES_JSON, writeJson(remote.categories()))
                            .set(Indexers.INDEXERS.INCLUDE_PARENT_CATEGORIES, 1)
                            .set(Indexers.INDEXERS.PRIORITY, remote.priority())
                            .set(Indexers.INDEXERS.ENABLE_RSS, 1)
                            .set(Indexers.INDEXERS.ENABLE_AUTOMATIC, 1)
                            .set(Indexers.INDEXERS.ENABLE_INTERACTIVE, 1)
                            .set(Indexers.INDEXERS.FREELEECH_ONLY, 0)
                            .set(Indexers.INDEXERS.DAILY_QUERY_LIMIT, 0)
                            .set(Indexers.INDEXERS.SEED_RATIO_LIMIT, remote.seedRatio())
                            .set(Indexers.INDEXERS.SEED_TIME_MINUTES, remote.seedTime())
                            .set(Indexers.INDEXERS.CONSECUTIVE_FAILURES, 0)
                            .set(Indexers.INDEXERS.ENABLED, 1)
                            .set(Indexers.INDEXERS.CREATED_AT, now)
                            .set(Indexers.INDEXERS.UPDATED_AT, now)
                            .execute();
                    imported++;
                } else {
                    writeDsl.update(Indexers.INDEXERS)
                            .set(Indexers.INDEXERS.NAME, remote.name())
                            .set(Indexers.INDEXERS.PROTOCOL, remote.protocol())
                            .set(Indexers.INDEXERS.BASE_URL, remote.proxyUrl())
                            .set(Indexers.INDEXERS.API_KEY_ENC, inst.getApiKeyEnc())
                            .set(Indexers.INDEXERS.CATEGORIES_JSON, writeJson(remote.categories()))
                            .set(Indexers.INDEXERS.PRIORITY, remote.priority())
                            .set(Indexers.INDEXERS.SEED_RATIO_LIMIT, remote.seedRatio())
                            .set(Indexers.INDEXERS.SEED_TIME_MINUTES, remote.seedTime())
                            .set(Indexers.INDEXERS.UPDATED_AT, now)
                            .where(Indexers.INDEXERS.ID.eq(match.getId()))
                            .execute();
                    updated++;
                }
            }

            int removed = 0;
            for (IndexersRecord ex : existing) {
                if (ex.getProwlarrIndexerId() != null && !seenIds.contains(ex.getProwlarrIndexerId())) {
                    writeDsl.deleteFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(ex.getId())).execute();
                    removed++;
                }
            }

            writeDsl.update(ProwlarrInstances.PROWLARR_INSTANCES)
                    .set(ProwlarrInstances.PROWLARR_INSTANCES.LAST_SYNCED_AT, now)
                    .set(ProwlarrInstances.PROWLARR_INSTANCES.LAST_ERROR, (String) null)
                    .set(ProwlarrInstances.PROWLARR_INSTANCES.UPDATED_AT, now)
                    .where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(instanceId))
                    .execute();

            auditService.record(AuditAction.PROWLARR_SYNCED, "INFO", AuthContext.current().orElse(null), "prowlarr", instanceId, null, null,
                    Map.of("imported", imported, "updated", updated, "removed", removed));
            return new ProwlarrSyncResult(true, imported, updated, removed, false,
                    "Synced " + (imported + updated) + " indexers (" + imported + " new, " + updated + " updated, " + removed + " removed)");
        } catch (Exception e) {
            writeDsl.update(ProwlarrInstances.PROWLARR_INSTANCES)
                    .set(ProwlarrInstances.PROWLARR_INSTANCES.LAST_ERROR, e.getMessage())
                    .set(ProwlarrInstances.PROWLARR_INSTANCES.UPDATED_AT, Instant.now().toString())
                    .where(ProwlarrInstances.PROWLARR_INSTANCES.ID.eq(instanceId))
                    .execute();
            return new ProwlarrSyncResult(false, 0, 0, 0, false, e.getMessage());
        }
    }

    private record ParsedProwlarrIndexer(
            int prowlarrId, String name, String protocol, String proxyUrl,
            int priority, List<Integer> categories, Double seedRatio, Integer seedTime
    ) {}

    private void collectMatchingCategories(JsonNode cat, Set<Integer> allowedBase, List<Integer> out) {
        int id = cat.path("id").asInt(-1);
        if (id >= 100000) {
            // Preserve tracker-specific extended 100xxx categories (e.g. MyAnonamouse ebooks/audiobooks)
            if (!out.contains(id)) out.add(id);
        } else if (allowedBase.contains(id)) {
            if (!out.contains(id)) out.add(id);
        }
        JsonNode subs = cat.path("subCategories");
        if (subs.isArray()) {
            for (JsonNode sub : subs) {
                collectMatchingCategories(sub, allowedBase, out);
            }
        }
    }

    private Double extractFieldDouble(JsonNode indexerNode, String fieldName) {
        JsonNode fields = indexerNode.path("fields");
        if (!fields.isArray()) return null;
        for (JsonNode f : fields) {
            if (fieldName.equalsIgnoreCase(f.path("name").asText())) {
                JsonNode v = f.path("value");
                if (v.isNumber()) return v.asDouble();
                if (v.isString() && !v.asText().isBlank()) {
                    try { return Double.parseDouble(v.asText()); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private Integer extractFieldInt(JsonNode indexerNode, String fieldName) {
        JsonNode fields = indexerNode.path("fields");
        if (!fields.isArray()) return null;
        for (JsonNode f : fields) {
            if (fieldName.equalsIgnoreCase(f.path("name").asText())) {
                JsonNode v = f.path("value");
                if (v.isNumber()) return v.asInt();
                if (v.isString() && !v.asText().isBlank()) {
                    try { return Integer.parseInt(v.asText()); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private int countQueriesLast24h(DSLContext dsl, String indexerId) {
        String cutoff = Instant.now().minus(24, ChronoUnit.HOURS).toString();
        Integer c = dsl.selectCount()
                .from(IndexerQueryCounts.INDEXER_QUERY_COUNTS)
                .where(IndexerQueryCounts.INDEXER_QUERY_COUNTS.INDEXER_ID.eq(indexerId))
                .and(IndexerQueryCounts.INDEXER_QUERY_COUNTS.QUERIED_AT.ge(cutoff))
                .fetchOneInto(Integer.class);
        return c == null ? 0 : c;
    }

    private IndexerView toIndexerView(IndexersRecord r, int used24h) {
        return new IndexerView(
                r.getId(), r.getProwlarrInstanceId(), r.getProwlarrIndexerId(), r.getName(), r.getProtocol(),
                r.getBaseUrl(), r.getApiKeyEnc() != null && !r.getApiKeyEnc().isBlank(),
                readIntList(r.getCategoriesJson()), r.getIncludeParentCategories() == 1,
                r.getPriority(), r.getEnableRss() == 1, r.getEnableAutomatic() == 1, r.getEnableInteractive() == 1,
                r.getFreeleechOnly() == 1, r.getDailyQueryLimit(), used24h,
                r.getSeedRatioLimit(), r.getSeedTimeMinutes(), r.getDownloadClientId(),
                r.getConsecutiveFailures(), r.getCooldownUntil(), r.getLastError(), r.getEnabled() == 1
        );
    }

    private ProwlarrView toProwlarrView(ProwlarrInstancesRecord r) {
        return new ProwlarrView(
                r.getId(), r.getName(), r.getBaseUrl(), r.getSyncEnabled() == 1,
                readIntList(r.getSyncCategoriesJson()), r.getLastSyncedAt(), r.getLastError()
        );
    }

    private String validateUrl(String url) {
        String trimmed = requireNonBlank(url, "baseUrl");
        ssrfGuard.validateUri(URI.create(trimmed), SsrfGuard.Policy.SERVICE);
        return trimmed;
    }

    private static String normalizeProtocol(String value) {
        if (value == null || value.isBlank()) return "TORZNAB";
        String up = value.trim().toUpperCase(Locale.ROOT);
        if (!List.of("NEWZNAB", "TORZNAB").contains(up)) {
            throw new IllegalArgumentException("Indexer protocol must be NEWZNAB or TORZNAB");
        }
        return up;
    }

    private static List<Integer> cleanCategories(List<Integer> cats) {
        if (cats == null || cats.isEmpty()) return List.of(7020, 3030, 7030);
        return cats.stream().filter(Objects::nonNull).filter(c -> c > 0).distinct().toList();
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static Optional<Integer> parseIntOpt(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        try { return Optional.of(Integer.parseInt(raw.trim())); } catch (NumberFormatException e) { return Optional.empty(); }
    }

    private List<Integer> readIntList(String json) {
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
}
