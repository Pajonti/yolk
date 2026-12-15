package eu.pajonti.yolk.metadata;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.MetadataReviewQueue;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.CustomMetadataProvidersRecord;
import eu.pajonti.yolk.jooq.tables.records.MetadataReviewQueueRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.HtmlSanitizerService;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Hot-swappable multi-source metadata aggregator (REQ-05-01 & REQ-05-02):
 * - Parallel search across built-in & Custom OpenAPI 3.0 providers on Virtual Threads with Caffeine cache.
 * - SSE live search streaming per provider.
 * - Field-by-field priority matrix (p1->p4), 4 apply modes (REPLACE_MISSING / REPLACE_ALL / REPLACE_WHEN_PROVIDED / SMART),
 *   strict locked_fields_json protection and review queue.
 */
@Service
public class MetadataAggregatorService {

    private static final Logger log = LoggerFactory.getLogger(MetadataAggregatorService.class);

    public enum ApplyMode {
        REPLACE_MISSING,
        REPLACE_ALL,
        REPLACE_WHEN_PROVIDED,
        SMART
    }

    public record ProviderInfo(String id, String displayName, boolean builtIn, boolean enabled) {}

    public record ReviewProposalView(
            String id,
            String workId,
            String provider,
            double confidence,
            List<MetadataCandidate> candidates,
            String status,
            String createdAt
    ) {}

    private final List<MetadataProvider> builtInProviders;
    private final CustomOpenApiProviderService customProviderService;
    private final SettingsRegistry settingsRegistry;
    private final WorkUpsertService workUpsertService;
    private final CoverStorageService coverStorage;
    private final HtmlSanitizerService htmlSanitizer;
    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ObjectMapper objectMapper;

    private final ExecutorService searchExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Cache<String, List<MetadataCandidate>> searchCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5))
            .maximumSize(500)
            .build();

    public MetadataAggregatorService(
            List<MetadataProvider> builtInProviders,
            CustomOpenApiProviderService customProviderService,
            SettingsRegistry settingsRegistry,
            WorkUpsertService workUpsertService,
            CoverStorageService coverStorage,
            HtmlSanitizerService htmlSanitizer,
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ObjectMapper objectMapper
    ) {
        this.builtInProviders = builtInProviders;
        this.customProviderService = customProviderService;
        this.settingsRegistry = settingsRegistry;
        this.workUpsertService = workUpsertService;
        this.coverStorage = coverStorage;
        this.htmlSanitizer = htmlSanitizer;
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.objectMapper = objectMapper;
    }

    public List<ProviderInfo> listProviders() {
        Set<String> enabled = enabledBuiltInIds();
        List<ProviderInfo> out = new ArrayList<>();
        for (MetadataProvider p : builtInProviders) {
            out.add(new ProviderInfo(p.id(), p.displayName(), true, enabled.contains(p.id())));
        }
        for (var cp : customProviderService.listAll()) {
            out.add(new ProviderInfo("custom:" + cp.name(), cp.name(), false, cp.enabled()));
        }
        return out;
    }

    public List<MetadataCandidate> searchAll(MetadataQuery query, List<String> providerFilter) {
        String cacheKey = (query.primarySearchText() + "|" + query.mediaType() + "|" + providerFilter).toLowerCase(Locale.ROOT);
        List<MetadataCandidate> cached = searchCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        List<CompletableFuture<List<MetadataCandidate>>> futures = new ArrayList<>();
        Set<String> enabled = enabledBuiltInIds();
        for (MetadataProvider p : builtInProviders) {
            if (!enabled.contains(p.id())) continue;
            if (providerFilter != null && !providerFilter.isEmpty() && !providerFilter.contains(p.id())) continue;
            if (!p.supportsMediaType(query.mediaType())) continue;
            futures.add(CompletableFuture.supplyAsync(() -> p.search(query), searchExecutor)
                    .completeOnTimeout(List.of(), 8, TimeUnit.SECONDS)
                    .exceptionally(ex -> List.of()));
        }
        for (CustomMetadataProvidersRecord cp : customProviderService.listEnabledRecords()) {
            String cpId = "custom:" + cp.getName();
            if (providerFilter != null && !providerFilter.isEmpty() && !providerFilter.contains(cpId)) continue;
            futures.add(CompletableFuture.supplyAsync(() -> customProviderService.searchProvider(cp, query), searchExecutor)
                    .completeOnTimeout(List.of(), 8, TimeUnit.SECONDS)
                    .exceptionally(ex -> List.of()));
        }

        List<MetadataCandidate> all = futures.stream()
                .map(CompletableFuture::join)
                .flatMap(List::stream)
                .sorted(Comparator.comparingDouble(MetadataCandidate::confidence).reversed())
                .toList();
        searchCache.put(cacheKey, all);
        return all;
    }

    public SseEmitter streamSearch(MetadataQuery query, List<String> providerFilter) {
        SseEmitter emitter = new SseEmitter(25_000L);
        searchExecutor.submit(() -> {
            try {
                Set<String> enabled = enabledBuiltInIds();
                List<CompletableFuture<Void>> tasks = new ArrayList<>();
                for (MetadataProvider p : builtInProviders) {
                    if (!enabled.contains(p.id())) continue;
                    if (providerFilter != null && !providerFilter.isEmpty() && !providerFilter.contains(p.id())) continue;
                    if (!p.supportsMediaType(query.mediaType())) continue;
                    tasks.add(CompletableFuture.runAsync(() -> {
                        try {
                            List<MetadataCandidate> hits = p.search(query);
                            if (!hits.isEmpty()) {
                                synchronized (emitter) {
                                    emitter.send(SseEmitter.event().name("candidates")
                                            .data(Map.of("provider", p.id(), "items", hits)));
                                }
                            }
                        } catch (Exception ignored) {
                            // Isolate individual provider errors
                        }
                    }, searchExecutor));
                }
                for (CustomMetadataProvidersRecord cp : customProviderService.listEnabledRecords()) {
                    String cpId = "custom:" + cp.getName();
                    if (providerFilter != null && !providerFilter.isEmpty() && !providerFilter.contains(cpId)) continue;
                    tasks.add(CompletableFuture.runAsync(() -> {
                        try {
                            List<MetadataCandidate> hits = customProviderService.searchProvider(cp, query);
                            if (!hits.isEmpty()) {
                                synchronized (emitter) {
                                    emitter.send(SseEmitter.event().name("candidates")
                                            .data(Map.of("provider", cpId, "items", hits)));
                                }
                            }
                        } catch (Exception ignored) {
                            // Isolate individual provider errors
                        }
                    }, searchExecutor));
                }
                CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).orTimeout(12, TimeUnit.SECONDS).exceptionally(ex -> null).join();
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().name("done").data(Map.of("completed", true)));
                    emitter.complete();
                }
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    /**
     * Merges candidates from multiple providers according to the field-by-field priority matrix (p1->p4).
     */
    public MetadataCandidate mergeByPriorityMatrix(List<MetadataCandidate> candidates, Map<String, List<String>> matrixOverride) {
        if (candidates == null || candidates.isEmpty()) {
            throw new IllegalArgumentException("No candidates to merge");
        }
        Map<String, List<String>> matrix = matrixOverride != null && !matrixOverride.isEmpty()
                ? matrixOverride
                : parsePriorityMatrix();
        MetadataCandidate primary = candidates.getFirst();

        String title = pickField(candidates, matrix.get("title"), MetadataCandidate::title);
        String subtitle = pickField(candidates, matrix.get("title"), MetadataCandidate::subtitle);
        String desc = pickField(candidates, matrix.get("description"), MetadataCandidate::description);
        List<String> authors = pickListField(candidates, matrix.get("authors"), MetadataCandidate::authors);
        List<String> narrators = pickListField(candidates, matrix.get("narrators"), MetadataCandidate::narrators);
        String publisher = pickField(candidates, matrix.get("publisher"), MetadataCandidate::publisher);
        String pubDate = pickField(candidates, matrix.get("publishedDate"), MetadataCandidate::publishedDate);
        Integer pubYear = pickField(candidates, matrix.get("publishedDate"), MetadataCandidate::publishedYear);
        String lang = pickField(candidates, matrix.get("language"), MetadataCandidate::language);
        Integer pages = pickField(candidates, matrix.get("pageCount"), MetadataCandidate::pageCount);
        String isbn13 = pickField(candidates, matrix.get("isbn"), MetadataCandidate::isbn13);
        String isbn10 = pickField(candidates, matrix.get("isbn"), MetadataCandidate::isbn10);
        String asin = pickField(candidates, matrix.get("asin"), MetadataCandidate::asin);
        String series = pickField(candidates, matrix.get("series"), MetadataCandidate::seriesName);
        String seriesPos = pickField(candidates, matrix.get("series"), MetadataCandidate::seriesPosition);
        String cover = pickField(candidates, matrix.get("cover"), MetadataCandidate::coverUrl);
        Double dur = pickField(candidates, matrix.get("duration"), MetadataCandidate::durationSeconds);

        Set<String> cats = new LinkedHashSet<>();
        Set<String> tags = new LinkedHashSet<>();
        Set<String> moods = new LinkedHashSet<>();
        for (MetadataCandidate c : candidates) {
            if (c.categories() != null) cats.addAll(c.categories());
            if (c.tags() != null) tags.addAll(c.tags());
            if (c.moods() != null) moods.addAll(c.moods());
        }

        return MetadataCandidate.builder("merged:" + primary.provider(), primary.externalId())
                .confidence(primary.confidence())
                .title(title)
                .subtitle(subtitle)
                .description(desc)
                .authors(authors)
                .narrators(narrators)
                .publisher(publisher)
                .publishedDate(pubDate)
                .publishedYear(pubYear)
                .language(lang)
                .pageCount(pages)
                .isbn13(isbn13)
                .isbn10(isbn10)
                .asin(asin)
                .seriesName(series)
                .seriesPosition(seriesPos)
                .categories(new ArrayList<>(cats))
                .tags(new ArrayList<>(tags))
                .moods(new ArrayList<>(moods))
                .coverUrl(cover)
                .durationSeconds(dur)
                .build();
    }

    @Transactional
    public Map<String, Object> applyCandidateToWork(
            String workId,
            MetadataCandidate candidate,
            ApplyMode explicitMode,
            Set<String> selectedFields
    ) {
        WorksRecord work = writeDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId))
                .fetchOne();
        if (work == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }

        ApplyMode mode = explicitMode != null ? explicitMode : ApplyMode.valueOf(settingsRegistry.getString("metadata.apply_mode"));
        double smartThreshold = Double.parseDouble(settingsRegistry.getString("metadata.smart_confidence_threshold"));
        Set<String> locked = parseStringSet(work.getLockedFieldsJson());
        List<String> appliedFields = new ArrayList<>();
        String now = Instant.now().toString();

        var upd = writeDsl.update(Works.WORKS).set(Works.WORKS.UPDATED_AT, now);

        if (canApply("title", candidate.title(), work.getTitle(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            String t = TextNormalizer.toCanonicalNfc(candidate.title());
            upd = upd.set(Works.WORKS.TITLE, t).set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(t));
            appliedFields.add("title");
        }
        if (canApply("subtitle", candidate.subtitle(), work.getSubtitle(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.SUBTITLE, candidate.subtitle());
            appliedFields.add("subtitle");
        }
        if (canApplyDescription(candidate.description(), work.getDescription(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.DESCRIPTION, htmlSanitizer.sanitizeDescription(candidate.description()));
            appliedFields.add("description");
        }
        if (canApply("publisher", candidate.publisher(), work.getPublisher(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.PUBLISHER, candidate.publisher());
            appliedFields.add("publisher");
        }
        if (canApply("publishedDate", candidate.publishedDate(), work.getPublishedDate(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.PUBLISHED_DATE, candidate.publishedDate());
            appliedFields.add("publishedDate");
        }
        if (canApply("publishedYear", candidate.publishedYear(), work.getPublishedYear(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.PUBLISHED_YEAR, candidate.publishedYear());
            appliedFields.add("publishedYear");
        }
        if (canApply("language", candidate.language(), work.getLanguage(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.LANGUAGE, candidate.language());
            appliedFields.add("language");
        }
        if (canApply("pageCount", candidate.pageCount(), work.getPageCount(), mode, candidate.confidence(), smartThreshold, locked, selectedFields)) {
            upd = upd.set(Works.WORKS.PAGE_COUNT, candidate.pageCount());
            appliedFields.add("pageCount");
        }

        upd.where(Works.WORKS.ID.eq(workId)).execute();

        // Apply relational metadata respecting locked fields
        ExtractedMetadata relMeta = new ExtractedMetadata();
        if (!locked.contains("authors") && fieldSelected("authors", selectedFields) && candidate.authors() != null) {
            candidate.authors().forEach(relMeta::addAuthor);
            if (!candidate.authors().isEmpty()) appliedFields.add("authors");
        }
        if (!locked.contains("narrators") && fieldSelected("narrators", selectedFields) && candidate.narrators() != null) {
            candidate.narrators().forEach(relMeta::addNarrator);
            if (!candidate.narrators().isEmpty()) appliedFields.add("narrators");
        }
        if (!locked.contains("series") && fieldSelected("series", selectedFields) && candidate.seriesName() != null) {
            relMeta.setSeriesName(candidate.seriesName());
            relMeta.setSeriesPositionStr(candidate.seriesPosition());
            appliedFields.add("series");
        }
        if (!locked.contains("categories") && fieldSelected("categories", selectedFields) && candidate.categories() != null) {
            candidate.categories().forEach(relMeta::addCategory);
        }
        if (!locked.contains("tags") && fieldSelected("tags", selectedFields) && candidate.tags() != null) {
            candidate.tags().forEach(relMeta::addTag);
        }
        if (!locked.contains("moods") && fieldSelected("moods", selectedFields) && candidate.moods() != null) {
            candidate.moods().forEach(relMeta::addMood);
        }
        if (!locked.contains("identifiers") && fieldSelected("identifiers", selectedFields)) {
            relMeta.setIsbn13(candidate.isbn13());
            relMeta.setIsbn10(candidate.isbn10());
            relMeta.setAsin(candidate.asin());
            if (candidate.externalId() != null && !candidate.externalId().isBlank()) {
                workUpsertService.upsertIdentifierOn(writeDsl, workId, candidate.provider(), candidate.externalId(), now);
            }
        }
        workUpsertService.attachMetadataRelationsOn(writeDsl, workId, relMeta, now);

        // Cover download (SSRF STRICT) if allowed and not locked
        if (!locked.contains("cover") && fieldSelected("cover", selectedFields)
                && candidate.coverUrl() != null && !candidate.coverUrl().isBlank()
                && (mode != ApplyMode.REPLACE_MISSING || work.getBookCoverPath() == null)) {
            try {
                CoverStorageService.StoredCover stored = coverStorage.downloadAndStoreCover(
                        workId, CoverStorageService.CoverSlot.BOOK, candidate.coverUrl()
                );
                writeDsl.update(Works.WORKS)
                        .set(Works.WORKS.BOOK_COVER_PATH, stored.relativePath())
                        .set(Works.WORKS.BOOK_COVER_HASH, stored.hash())
                        .where(Works.WORKS.ID.eq(workId))
                        .execute();
                appliedFields.add("cover");
            } catch (Exception e) {
                log.debug("Skipped remote cover download for work {}: {}", workId, e.getMessage());
            }
        }

        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, workId);
        recomputeCompletenessScoreOn(writeDsl, workId);
        return Map.of("workId", workId, "appliedFields", appliedFields, "lockedFields", locked);
    }

    @Transactional
    public ReviewProposalView queueReviewProposal(String workId, String provider, List<MetadataCandidate> candidates) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        double conf = candidates.isEmpty() ? 0.0 : candidates.getFirst().confidence();
        String json = writeJson(candidates);
        writeDsl.insertInto(MetadataReviewQueue.METADATA_REVIEW_QUEUE)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.ID, id)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.WORK_ID, workId)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.PROVIDER, provider)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.CONFIDENCE, conf)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.CANDIDATES_JSON, json)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.STATUS, "PENDING")
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.CREATED_AT, now)
                .execute();
        return new ReviewProposalView(id, workId, provider, conf, candidates, "PENDING", now);
    }

    public List<ReviewProposalView> listReviewQueue(String status) {
        String st = (status == null || status.isBlank()) ? "PENDING" : status.toUpperCase();
        return readDsl.selectFrom(MetadataReviewQueue.METADATA_REVIEW_QUEUE)
                .where(MetadataReviewQueue.METADATA_REVIEW_QUEUE.STATUS.eq(st))
                .orderBy(MetadataReviewQueue.METADATA_REVIEW_QUEUE.CREATED_AT.desc())
                .limit(100)
                .fetch(this::toProposalView);
    }

    @Transactional
    public Map<String, Object> resolveReviewProposal(String id, boolean approve, int candidateIndex, Set<String> selectedFields) {
        MetadataReviewQueueRecord rec = writeDsl.selectFrom(MetadataReviewQueue.METADATA_REVIEW_QUEUE)
                .where(MetadataReviewQueue.METADATA_REVIEW_QUEUE.ID.eq(id))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Review proposal not found");
        }
        String now = Instant.now().toString();
        if (!approve) {
            writeDsl.update(MetadataReviewQueue.METADATA_REVIEW_QUEUE)
                    .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.STATUS, "REJECTED")
                    .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.RESOLVED_AT, now)
                    .where(MetadataReviewQueue.METADATA_REVIEW_QUEUE.ID.eq(id))
                    .execute();
            return Map.of("id", id, "status", "REJECTED");
        }

        List<MetadataCandidate> candidates = readCandidates(rec.getCandidatesJson());
        if (candidates.isEmpty() || candidateIndex < 0 || candidateIndex >= candidates.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid candidate index");
        }
        Map<String, Object> applied = applyCandidateToWork(rec.getWorkId(), candidates.get(candidateIndex), null, selectedFields);
        writeDsl.update(MetadataReviewQueue.METADATA_REVIEW_QUEUE)
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.STATUS, "APPROVED")
                .set(MetadataReviewQueue.METADATA_REVIEW_QUEUE.RESOLVED_AT, now)
                .where(MetadataReviewQueue.METADATA_REVIEW_QUEUE.ID.eq(id))
                .execute();
        return Map.of("id", id, "status", "APPROVED", "applied", applied);
    }

    private void recomputeCompletenessScoreOn(DSLContext dsl, String workId) {
        WorksRecord w = dsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (w == null) return;
        int score = 0;
        if (w.getTitle() != null && !w.getTitle().isBlank()) score += 20;
        if (w.getFtsAuthorsText() != null && !w.getFtsAuthorsText().isBlank()) score += 20;
        if (w.getDescription() != null && !w.getDescription().isBlank()) score += 15;
        if (w.getBookCoverPath() != null || w.getAudioCoverPath() != null) score += 15;
        if (w.getPublishedYear() != null) score += 10;
        if (w.getLanguage() != null && !w.getLanguage().isBlank()) score += 10;
        if (w.getFtsIdentifiersText() != null && !w.getFtsIdentifiersText().isBlank()) score += 10;
        dsl.update(Works.WORKS).set(Works.WORKS.METADATA_MATCH_SCORE, (double) score).where(Works.WORKS.ID.eq(workId)).execute();
    }

    private boolean canApply(
            String field, Object incoming, Object existing, ApplyMode mode,
            double confidence, double smartThreshold, Set<String> locked, Set<String> selected
    ) {
        if (locked.contains(field) || !fieldSelected(field, selected)) return false;
        boolean hasIncoming = incoming != null && !(incoming instanceof String s && s.isBlank());
        boolean hasExisting = existing != null && !(existing instanceof String s && s.isBlank());
        return switch (mode) {
            case REPLACE_ALL -> true;
            case REPLACE_WHEN_PROVIDED -> hasIncoming;
            case REPLACE_MISSING -> hasIncoming && !hasExisting;
            case SMART -> hasIncoming && (!hasExisting || confidence >= smartThreshold);
        };
    }

    private boolean canApplyDescription(
            String incoming, String existing, ApplyMode mode,
            double confidence, double smartThreshold, Set<String> locked, Set<String> selected
    ) {
        if (locked.contains("description") || !fieldSelected("description", selected)) return false;
        boolean hasIncoming = incoming != null && !incoming.isBlank();
        boolean hasExisting = existing != null && !existing.isBlank();
        if (mode == ApplyMode.SMART) {
            return hasIncoming && (!hasExisting || (confidence >= smartThreshold && incoming.length() > existing.length()));
        }
        return canApply("description", incoming, existing, mode, confidence, smartThreshold, locked, selected);
    }

    private boolean fieldSelected(String field, Set<String> selected) {
        return selected == null || selected.isEmpty() || selected.contains(field);
    }

    private <T> T pickField(List<MetadataCandidate> candidates, List<String> priority, java.util.function.Function<MetadataCandidate, T> getter) {
        if (priority != null) {
            for (String p : priority) {
                for (MetadataCandidate c : candidates) {
                    if (c.provider().equalsIgnoreCase(p)) {
                        T val = getter.apply(c);
                        if (val != null && !(val instanceof String s && s.isBlank())) return val;
                    }
                }
            }
        }
        for (MetadataCandidate c : candidates) {
            T val = getter.apply(c);
            if (val != null && !(val instanceof String s && s.isBlank())) return val;
        }
        return null;
    }

    private List<String> pickListField(List<MetadataCandidate> candidates, List<String> priority, java.util.function.Function<MetadataCandidate, List<String>> getter) {
        if (priority != null) {
            for (String p : priority) {
                for (MetadataCandidate c : candidates) {
                    if (c.provider().equalsIgnoreCase(p)) {
                        List<String> val = getter.apply(c);
                        if (val != null && !val.isEmpty()) return val;
                    }
                }
            }
        }
        for (MetadataCandidate c : candidates) {
            List<String> val = getter.apply(c);
            if (val != null && !val.isEmpty()) return val;
        }
        return List.of();
    }

    private Set<String> enabledBuiltInIds() {
        String raw = settingsRegistry.getString("metadata.enabled_providers");
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    private Map<String, List<String>> parsePriorityMatrix() {
        try {
            return objectMapper.readValue(settingsRegistry.getString("metadata.priority_matrix_json"), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Set<String> parseStringSet(String json) {
        if (json == null || json.isBlank()) return Set.of();
        try {
            return new LinkedHashSet<>(objectMapper.readValue(json, new TypeReference<List<String>>() {}));
        } catch (Exception e) {
            return Set.of();
        }
    }

    private List<MetadataCandidate> readCandidates(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private ReviewProposalView toProposalView(MetadataReviewQueueRecord r) {
        return new ReviewProposalView(
                r.getId(), r.getWorkId(), r.getProvider(), r.getConfidence(),
                readCandidates(r.getCandidatesJson()), r.getStatus(), r.getCreatedAt()
        );
    }

    private String writeJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "[]";
        }
    }
}
