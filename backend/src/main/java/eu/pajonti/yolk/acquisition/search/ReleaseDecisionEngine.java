package eu.pajonti.yolk.acquisition.search;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.IndexersRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * Explainable release evaluation & scoring engine:
 * - Parallel Virtual-Thread indexer execution with 60s timeout
 * - 10 explicit rejection specs
 * - Transparent multi-factor ScoreBreakdown + upgrade cutoff check
 * - Stores last search debug trace in Caffeine for /api/v1/acquisition/search/last-debug
 */
@Service
public class ReleaseDecisionEngine {

    private static final Pattern NON_BOOK_NOISE = Pattern.compile(
            "(?i)\\b(1080p|2160p|720p|4K|WEB-DL|WEBRip|BluRay|BDRip|DVDRip|x264|x265|HEVC|H\\.264|MKV|MP4|AVI|PC[ ._-]GAME|REPACK|CODEX|FITGIRL|ISO|APK|EXE|DMG)\\b"
    );
    private static final Pattern MULTI_BOOK_PACK = Pattern.compile(
            "(?i)(?:\\b(?:complete\\s+series|box\\s*set|omnibus|collection|trilogy|anthology|pack|integrale\\s+\\d+-\\d+|tomes?\\s*\\d+\\s*(?:a|à|-)\\s*\\d+|books?\\s*\\d+\\s*-\\s*\\d+)\\b)"
    );
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "from", "les", "des", "une", "dans", "pour", "avec", "sur", "par", "der", "die", "das"
    );

    private final DSLContext readDsl;
    private final IndexerService indexerService;
    private final NewznabTorznabClient torznabClient;
    private final ProfilesService profilesService;
    private final SettingsRegistry settingsRegistry;
    private final ObjectMapper objectMapper;

    private final Cache<String, ReleaseCandidate.SearchDebugTrace> debugTraceCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(2))
            .maximumSize(100)
            .build();
    private volatile String lastDebugKey = null;

    public ReleaseDecisionEngine(
            @Qualifier("readDsl") DSLContext readDsl,
            IndexerService indexerService,
            NewznabTorznabClient torznabClient,
            ProfilesService profilesService,
            SettingsRegistry settingsRegistry,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.indexerService = indexerService;
        this.torznabClient = torznabClient;
        this.profilesService = profilesService;
        this.settingsRegistry = settingsRegistry;
        this.objectMapper = objectMapper;
    }

    public record EvaluationContext(
            String workId,
            String title,
            List<String> siblingTitles,
            List<String> authorNamesAndAliases,
            Set<String> identifiers,
            Integer publishedYear,
            Double durationSeconds,
            String mediaSlot,
            String currentInstalledFormat,
            ProfilesService.QualityProfileView qualityProfile,
            ProfilesService.MetadataProfileView metadataProfile,
            String editionPreference,
            List<String> preferredNarrators,
            List<String> globalRejectWords,
            boolean automaticSearch,
            Set<String> blocklistedGuids,
            Set<String> blocklistedHashes
    ) {}

    public ReleaseCandidate.SearchDebugTrace getLastDebugTrace(String workId) {
        if (workId != null && !workId.isBlank()) {
            return debugTraceCache.getIfPresent(workId);
        }
        return lastDebugKey == null ? null : debugTraceCache.getIfPresent(lastDebugKey);
    }

    public ReleaseCandidate.InteractiveSearchResult searchWork(String workId, String mediaSlot, boolean automatic) {
        EvaluationContext ctx = loadContextForWork(workId, mediaSlot, automatic);
        List<QueryCascadeBuilder.SearchQueryVariant> cascade = QueryCascadeBuilder.buildCascade(
                ctx.title(),
                ctx.authorNamesAndAliases().isEmpty() ? "" : ctx.authorNamesAndAliases().getFirst(),
                ctx.identifiers()
        );

        Set<String> expectedTitleTokens = extractSignificantTokens(ctx.title());
        for (String sib : ctx.siblingTitles()) {
            expectedTitleTokens.addAll(extractSignificantTokens(sib));
        }

        List<IndexersRecord> indexers = indexerService.listActiveRecords(automatic);
        List<ReleaseCandidate.RawRelease> rawReleases = Collections.synchronizedList(new ArrayList<>());
        List<ReleaseCandidate.IndexerTrace> traces = Collections.synchronizedList(new ArrayList<>());

        if (!indexers.isEmpty()) {
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>();
                for (IndexersRecord idx : indexers) {
                    futures.add(executor.submit(() -> {
                        var outcome = torznabClient.searchIndexer(idx, cascade, ctx.mediaSlot(), expectedTitleTokens);
                        rawReleases.addAll(outcome.releases());
                        traces.add(outcome.trace());
                    }));
                }
                long deadline = System.currentTimeMillis() + 60_000L;
                for (Future<?> f : futures) {
                    long remaining = Math.max(100L, deadline - System.currentTimeMillis());
                    try {
                        f.get(remaining, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException te) {
                        f.cancel(true);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        List<ReleaseCandidate.RawRelease> deduped = deduplicate(rawReleases);
        List<ReleaseCandidate.EvaluatedRelease> accepted = new ArrayList<>();
        List<ReleaseCandidate.EvaluatedRelease> rejected = new ArrayList<>();

        for (ReleaseCandidate.RawRelease raw : deduped) {
            ReleaseCandidate.EvaluatedRelease eval = evaluateCandidate(raw, ctx);
            if (eval.accepted()) {
                accepted.add(eval);
            } else {
                rejected.add(eval);
            }
        }

        accepted.sort(Comparator.comparingDouble((ReleaseCandidate.EvaluatedRelease e) -> e.score().total()).reversed());
        rejected.sort(Comparator.comparingDouble((ReleaseCandidate.EvaluatedRelease e) -> e.score().total()).reversed());

        ReleaseCandidate.SearchDebugTrace trace = new ReleaseCandidate.SearchDebugTrace(
                ctx.workId(), ctx.title(), ctx.mediaSlot(), Instant.now().toString(),
                cascade, new ArrayList<>(traces), deduped.size(), accepted.size(), rejected.size()
        );
        debugTraceCache.put(ctx.workId(), trace);
        lastDebugKey = ctx.workId();

        return new ReleaseCandidate.InteractiveSearchResult(ctx.workId(), ctx.mediaSlot(), accepted, rejected, trace);
    }

    public ReleaseCandidate.EvaluatedRelease evaluateCandidate(ReleaseCandidate.RawRelease raw, EvaluationContext ctx) {
        List<ReleaseCandidate.RejectionReason> rejections = new ArrayList<>();
        String title = raw.title() == null ? "" : raw.title();
        String foldedTitle = TextNormalizer.foldForSearch(title);

        // 1. NonBookNoiseSpec
        if (NON_BOOK_NOISE.matcher(title).find()) {
            rejections.add(new ReleaseCandidate.RejectionReason("NonBookNoiseSpec", "Release matches video/software/game noise pattern"));
        }

        // 2. TitleAuthorRelevanceSpec (including contributor aliases & sibling edition titles)
        if (!matchesTitleAndAuthor(foldedTitle, raw.title(), ctx)) {
            rejections.add(new ReleaseCandidate.RejectionReason("TitleAuthorRelevanceSpec", "Release title does not match book title or known author/aliases"));
        }

        // 3. RejectWordsSpec
        for (String bad : ctx.globalRejectWords()) {
            String needle = TextNormalizer.foldForSearch(bad);
            if (!needle.isBlank() && foldedTitle.contains(needle) && !TextNormalizer.foldForSearch(ctx.title()).contains(needle)) {
                rejections.add(new ReleaseCandidate.RejectionReason("RejectWordsSpec", "Contains rejected word: " + bad));
                break;
            }
        }

        // 4. LanguageSpec
        List<String> allowedLangs = ctx.metadataProfile().allowedLanguages();
        if (raw.detectedLanguage() != null && !allowedLangs.isEmpty() && !allowedLangs.contains(raw.detectedLanguage())) {
            rejections.add(new ReleaseCandidate.RejectionReason("LanguageSpec",
                    "Detected language '" + raw.detectedLanguage() + "' not in allowed languages " + allowedLangs));
        }

        // 5. MultiBookPackSpec
        if (ctx.metadataProfile().skipPartsAndSets() && MULTI_BOOK_PACK.matcher(title).find()
                && !MULTI_BOOK_PACK.matcher(ctx.title()).find()) {
            rejections.add(new ReleaseCandidate.RejectionReason("MultiBookPackSpec", "Multi-book pack/omnibus skipped by MetadataProfile"));
        }

        // 6. DeadTorrentSpec (0 seeders rejected in automatic search; flagged clearly)
        if ("TORRENT".equalsIgnoreCase(raw.protocol()) && raw.seeders() <= 0 && ctx.automaticSearch()) {
            rejections.add(new ReleaseCandidate.RejectionReason("DeadTorrentSpec", "Torrent has 0 seeders"));
        }

        // 7. EditionAllowedSpec (PREFER_UNABRIDGED / REQUIRE_UNABRIDGED)
        if ("REQUIRE_UNABRIDGED".equalsIgnoreCase(ctx.editionPreference()) && raw.abridged()) {
            rejections.add(new ReleaseCandidate.RejectionReason("EditionAllowedSpec", "Abridged edition rejected by REQUIRE_UNABRIDGED preference"));
        }

        // 8. PreferredNarratorsSpec (hard check only if explicitly required; otherwise scored)
        boolean narratorMatch = false;
        if (!ctx.preferredNarrators().isEmpty()) {
            for (String pref : ctx.preferredNarrators()) {
                String foldedPref = TextNormalizer.foldForSearch(pref);
                if (!foldedPref.isBlank() && (foldedTitle.contains(foldedPref)
                        || (raw.extractedNarrator() != null && TextNormalizer.foldForSearch(raw.extractedNarrator()).contains(foldedPref)))) {
                    narratorMatch = true;
                    break;
                }
            }
        }

        // 9. SizeBoundsSpec & QualityProfile allowed formats
        double sizeMb = raw.sizeBytes() > 0 ? raw.sizeBytes() / (1024.0 * 1024.0) : 0.0;
        if (sizeMb > 0) {
            if (ctx.qualityProfile().minSizeMb() > 0 && sizeMb < ctx.qualityProfile().minSizeMb()) {
                rejections.add(new ReleaseCandidate.RejectionReason("SizeBoundsSpec",
                        String.format(Locale.ROOT, "Size %.1f MiB below minimum %.1f MiB", sizeMb, ctx.qualityProfile().minSizeMb())));
            }
            if (ctx.qualityProfile().maxSizeMb() > 0 && sizeMb > ctx.qualityProfile().maxSizeMb()) {
                rejections.add(new ReleaseCandidate.RejectionReason("SizeBoundsSpec",
                        String.format(Locale.ROOT, "Size %.1f MiB exceeds maximum %.1f MiB", sizeMb, ctx.qualityProfile().maxSizeMb())));
            }
        }
        List<String> profileFormats = ctx.qualityProfile().formats();
        int formatRankIdx = profileFormats.indexOf(raw.detectedFormat());
        if (!"UNKNOWN".equals(raw.detectedFormat()) && !profileFormats.isEmpty() && formatRankIdx < 0) {
            rejections.add(new ReleaseCandidate.RejectionReason("QualityFormatSpec",
                    "Format '" + raw.detectedFormat() + "' not allowed in QualityProfile '" + ctx.qualityProfile().name() + "'"));
        }

        // 10. BlocklistedSpec
        if (ctx.blocklistedGuids().contains(raw.guid())
                || (raw.infoHash() != null && ctx.blocklistedHashes().contains(raw.infoHash().toLowerCase(Locale.ROOT)))) {
            rejections.add(new ReleaseCandidate.RejectionReason("BlocklistedSpec", "Release is on the blocklist"));
        }

        // Upgrade / Cutoff evaluation
        boolean isUpgrade = false;
        boolean meetsCutoff = false;
        if (ctx.qualityProfile().cutoffFormat() != null && ctx.qualityProfile().cutoffFormat().equalsIgnoreCase(raw.detectedFormat())) {
            meetsCutoff = true;
        }
        if (ctx.currentInstalledFormat() != null && !ctx.currentInstalledFormat().isBlank()) {
            int currentIdx = profileFormats.indexOf(ctx.currentInstalledFormat().toUpperCase(Locale.ROOT));
            if (currentIdx >= 0 && formatRankIdx >= 0 && formatRankIdx < currentIdx) {
                isUpgrade = true;
                if (!ctx.qualityProfile().upgradeAllowed()) {
                    rejections.add(new ReleaseCandidate.RejectionReason("UpgradeDisallowedSpec", "Upgrades are disabled on this QualityProfile"));
                }
            }
        }

        // Transparent Composite Scoring
        ReleaseCandidate.ScoreBreakdown breakdown = computeScore(raw, ctx, formatRankIdx, narratorMatch);
        return new ReleaseCandidate.EvaluatedRelease(raw, rejections.isEmpty(), isUpgrade, meetsCutoff, breakdown, rejections);
    }

    private ReleaseCandidate.ScoreBreakdown computeScore(
            ReleaseCandidate.RawRelease raw,
            EvaluationContext ctx,
            int formatRankIdx,
            boolean narratorMatch
    ) {
        Map<String, Double> notes = new LinkedHashMap<>();
        List<String> formats = ctx.qualityProfile().formats();
        double formatScore = 0.0;
        if (formatRankIdx >= 0 && !formats.isEmpty()) {
            formatScore = Math.max(10.0, 50.0 - formatRankIdx * (40.0 / Math.max(1, formats.size())));
        } else if ("UNKNOWN".equals(raw.detectedFormat())) {
            formatScore = 15.0;
        }
        notes.put("format:" + raw.detectedFormat(), round1(formatScore));

        double languageScore = 0.0;
        List<String> allowed = ctx.metadataProfile().allowedLanguages();
        if (raw.detectedLanguage() != null) {
            int langIdx = allowed.indexOf(raw.detectedLanguage());
            if (langIdx == 0) languageScore = 20.0;
            else if (langIdx > 0) languageScore = Math.max(5.0, 15.0 - langIdx * 3.0);
        } else {
            languageScore = 6.0; // neutral unknown language
        }

        double editionScore = 0.0;
        if (raw.retail()) editionScore += 10.0;
        if (raw.unabridged()) editionScore += 12.0;
        if (raw.abridged()) editionScore -= 15.0;

        double narratorScore = narratorMatch ? 18.0 : 0.0;

        double yearScore = 0.0;
        if (ctx.publishedYear() != null && raw.extractedYear() != null) {
            int diff = Math.abs(ctx.publishedYear() - raw.extractedYear());
            if (diff == 0) yearScore = 8.0;
            else if (diff <= 2) yearScore = 4.0;
        }

        // Bounded log10 popularity bonus (prevents huge seeder counts from drowning format/language)
        double popularityScore = raw.seeders() > 0 ? Math.min(12.0, Math.log10(raw.seeders() + 1.0) * 5.0) : 0.0;
        if (raw.freeleech()) {
            popularityScore += 4.0;
            notes.put("freeleech", 4.0);
        }

        // Audio density bonus/penalty (ideal audiobook ~0.5 - 1.5 MiB/min = ~64-192 kbps)
        double audioDensityScore = 0.0;
        if ("AUDIOBOOK".equalsIgnoreCase(ctx.mediaSlot()) && ctx.durationSeconds() != null && ctx.durationSeconds() > 600 && raw.sizeBytes() > 0) {
            double minutes = ctx.durationSeconds() / 60.0;
            double mibPerMin = (raw.sizeBytes() / (1024.0 * 1024.0)) / minutes;
            if (mibPerMin >= 0.4 && mibPerMin <= 2.0) {
                audioDensityScore = 8.0;
            } else if (mibPerMin < 0.2 || mibPerMin > 5.0) {
                audioDensityScore = -6.0;
            }
            notes.put("audioMibPerMin", round1(mibPerMin));
        }

        double identifierMatchScore = 0.0;
        String compactTitle = raw.title().replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        for (String id : ctx.identifiers()) {
            if (id.length() >= 10 && compactTitle.contains(id)) {
                identifierMatchScore = 25.0;
                notes.put("exactIdMatch", 25.0);
                break;
            }
        }

        // Lower numeric indexer priority = higher precedence (1..100 -> +10..0)
        double indexerPriorityScore = Math.max(0.0, (100 - Math.clamp(raw.indexerPriority(), 1, 100)) / 10.0);

        double total = round1(formatScore + languageScore + editionScore + narratorScore
                + yearScore + popularityScore + audioDensityScore + identifierMatchScore + indexerPriorityScore);

        return new ReleaseCandidate.ScoreBreakdown(
                total, round1(formatScore), round1(languageScore), round1(editionScore),
                round1(narratorScore), round1(yearScore), round1(popularityScore),
                round1(audioDensityScore), round1(identifierMatchScore), round1(indexerPriorityScore), notes
        );
    }

    private boolean matchesTitleAndAuthor(String foldedReleaseTitle, String rawTitle, EvaluationContext ctx) {
        // Direct ISBN/ASIN match always counts as relevant
        String compactRelease = rawTitle.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        for (String id : ctx.identifiers()) {
            if (id.length() >= 10 && compactRelease.contains(id)) {
                return true;
            }
        }

        List<String> candidateTitles = new ArrayList<>();
        candidateTitles.add(ctx.title());
        candidateTitles.addAll(ctx.siblingTitles());

        boolean titleMatched = false;
        for (String candTitle : candidateTitles) {
            Set<String> tokens = extractSignificantTokens(candTitle);
            if (tokens.isEmpty()) continue;
            long hits = tokens.stream().filter(foldedReleaseTitle::contains).count();
            double ratio = (double) hits / tokens.size();
            if (ratio >= 0.6 || (tokens.size() == 1 && hits == 1)) {
                titleMatched = true;
                break;
            }
            // Also check number-folded variant
            Set<String> numTokens = extractSignificantTokens(QueryCascadeBuilder.foldNumbersAndVolumes(candTitle));
            if (!numTokens.isEmpty()) {
                long numHits = numTokens.stream().filter(foldedReleaseTitle::contains).count();
                if ((double) numHits / numTokens.size() >= 0.6) {
                    titleMatched = true;
                    break;
                }
            }
        }
        if (!titleMatched) return false;

        // If author list is empty, title match suffices
        if (ctx.authorNamesAndAliases().isEmpty()) return true;

        // Require at least surname or alias hit when release has multiple words
        for (String author : ctx.authorNamesAndAliases()) {
            String foldedAuthor = TextNormalizer.foldForSearch(author);
            String[] parts = foldedAuthor.split("\\s+");
            String surname = parts.length > 0 ? parts[parts.length - 1] : "";
            if (surname.length() >= 3 && foldedReleaseTitle.contains(surname)) {
                return true;
            }
        }
        // Fallback: accept if 100% of a multi-word title matches verbatim even without author in filename
        Set<String> mainTokens = extractSignificantTokens(ctx.title());
        return mainTokens.size() >= 2 && mainTokens.stream().allMatch(foldedReleaseTitle::contains);
    }

    public EvaluationContext loadContextForWork(String workId, String mediaSlot, boolean automatic) {
        WorksRecord work = readDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        if (work == null) throw new IllegalArgumentException("Work not found: " + workId);

        String slot = (mediaSlot == null || mediaSlot.isBlank())
                ? ("AUDIOBOOK".equalsIgnoreCase(work.getMediaMode()) ? "AUDIOBOOK"
                : "COMIC".equalsIgnoreCase(work.getMediaMode()) ? "COMIC" : "EBOOK")
                : mediaSlot.trim().toUpperCase(Locale.ROOT);

        List<String> siblingTitles = readDsl.select(Editions.EDITIONS.TITLE)
                .from(Editions.EDITIONS)
                .where(Editions.EDITIONS.WORK_ID.eq(workId))
                .and(Editions.EDITIONS.TITLE.isNotNull())
                .fetchInto(String.class);

        var primaryAuthors = readDsl.select(
                        Contributors.CONTRIBUTORS.ID,
                        Contributors.CONTRIBUTORS.NAME,
                        Contributors.CONTRIBUTORS.QUALITY_PROFILE_ID,
                        Contributors.CONTRIBUTORS.METADATA_PROFILE_ID,
                        Contributors.CONTRIBUTORS.EDITION_PREFERENCE,
                        Contributors.CONTRIBUTORS.PREFERRED_NARRATORS_JSON
                )
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR"))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetch();

        List<String> authorsAndAliases = new ArrayList<>();
        String qualityProfileId = null;
        String metadataProfileId = null;
        String editionPref = "PREFER_UNABRIDGED";
        List<String> preferredNarrators = new ArrayList<>();

        for (var row : primaryAuthors) {
            authorsAndAliases.add(row.value2());
            if (qualityProfileId == null) qualityProfileId = row.value3();
            if (metadataProfileId == null) metadataProfileId = row.value4();
            if (row.value5() != null && !row.value5().isBlank()) editionPref = row.value5();
            if (preferredNarrators.isEmpty() && row.value6() != null) {
                preferredNarrators.addAll(readStringList(row.value6()));
            }
            List<String> aliases = readDsl.select(ContributorAliases.CONTRIBUTOR_ALIASES.ALIAS_NAME)
                    .from(ContributorAliases.CONTRIBUTOR_ALIASES)
                    .where(ContributorAliases.CONTRIBUTOR_ALIASES.CONTRIBUTOR_ID.eq(row.value1()))
                    .fetchInto(String.class);
            authorsAndAliases.addAll(aliases);
        }

        Set<String> identifiers = new LinkedHashSet<>(readDsl.select(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .fetchInto(String.class)
                .stream()
                .map(s -> s.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT))
                .toList());

        String currentFormat = readDsl.select(MediaFiles.MEDIA_FILES.FILE_TYPE)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq(slot))
                .and(MediaFiles.MEDIA_FILES.ROLE.eq("PRIMARY"))
                .limit(1)
                .fetchOneInto(String.class);

        Set<String> blocklistedGuids = new HashSet<>();
        Set<String> blocklistedHashes = new HashSet<>();
        readDsl.selectFrom(Blocklist.BLOCKLIST)
                .where(Blocklist.BLOCKLIST.SCOPE.eq("RELEASE")
                        .or(Blocklist.BLOCKLIST.SCOPE.eq("BOOK").and(Blocklist.BLOCKLIST.WORK_ID.eq(workId))))
                .fetch()
                .forEach(b -> {
                    if (b.getReleaseGuid() != null && !b.getReleaseGuid().isBlank()) blocklistedGuids.add(b.getReleaseGuid());
                    if (b.getInfoHash() != null && !b.getInfoHash().isBlank()) blocklistedHashes.add(b.getInfoHash().toLowerCase(Locale.ROOT));
                });

        String rawRejects = settingsRegistry.getString("acquisition.reject_words");
        List<String> rejectWords = Arrays.stream(rawRejects.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();

        return new EvaluationContext(
                workId, work.getTitle(), siblingTitles, authorsAndAliases, identifiers,
                work.getPublishedYear(), work.getDurationSeconds(), slot, currentFormat,
                profilesService.resolveQualityProfile(qualityProfileId, slot),
                profilesService.resolveMetadataProfile(metadataProfileId),
                editionPref, preferredNarrators, rejectWords, automatic,
                blocklistedGuids, blocklistedHashes
        );
    }

    private List<ReleaseCandidate.RawRelease> deduplicate(List<ReleaseCandidate.RawRelease> raw) {
        Map<String, ReleaseCandidate.RawRelease> map = new LinkedHashMap<>();
        for (ReleaseCandidate.RawRelease r : raw) {
            String key = (r.infoHash() != null && !r.infoHash().isBlank())
                    ? "hash:" + r.infoHash().toLowerCase(Locale.ROOT)
                    : "guid:" + r.indexerId() + ":" + r.guid();
            map.putIfAbsent(key, r);
        }
        return new ArrayList<>(map.values());
    }

    public static Set<String> extractSignificantTokens(String text) {
        String folded = TextNormalizer.foldForSearch(text);
        if (folded.isBlank()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (String tok : folded.split("\\s+")) {
            if (tok.length() >= 3 && !STOP_WORDS.contains(tok)) {
                out.add(tok);
            }
        }
        if (out.isEmpty()) {
            for (String tok : folded.split("\\s+")) {
                if (!tok.isBlank()) out.add(tok);
            }
        }
        return out;
    }

    private List<String> readStringList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
