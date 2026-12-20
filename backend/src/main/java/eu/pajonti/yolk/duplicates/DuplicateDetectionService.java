package eu.pajonti.yolk.duplicates;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.DuplicateBookKeys;
import eu.pajonti.yolk.jooq.tables.DuplicateDismissals;
import eu.pajonti.yolk.jooq.tables.Editions;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 5-Signal Incremental Duplicate Indexer & Union-Find Clustering Engine (REQ-03-07):
 * Signals: ISBN (1.00), EXTERNAL_ID (0.98), TITLE_AUTHOR (0.90), SAME_FOLDER (0.80), FILENAME (0.75).
 */
@Service
public class DuplicateDetectionService {

    public static final String SIG_ISBN = "ISBN";
    public static final String SIG_EXTERNAL_ID = "EXTERNAL_ID";
    public static final String SIG_TITLE_AUTHOR = "TITLE_AUTHOR";
    public static final String SIG_SAME_FOLDER = "SAME_FOLDER";
    public static final String SIG_FILENAME = "FILENAME";

    public record ScanSummary(
            int worksIndexed,
            int keysGenerated,
            int openGroupsCount
    ) {}

    public record DuplicateWorkItem(
            String workId,
            String libraryId,
            String title,
            List<String> authors,
            List<String> formats,
            int fileCount,
            long totalSizeBytes,
            int metadataScore,
            String primaryFileId,
            String bookCoverHash,
            String addedAt
    ) {}

    public record DuplicateGroupView(
            String groupId,
            List<String> signals,
            double maxConfidence,
            List<String> matchedKeys,
            boolean dismissed,
            List<DuplicateWorkItem> members
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;

    public DuplicateDetectionService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogSecurityScope securityScope
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.securityScope = securityScope;
    }

    @Transactional
    public ScanSummary rebuildIndex(YolkPrincipal principal, String libraryId) {
        var cond = Works.WORKS.DELETED_AT.isNull();
        if (libraryId != null && !libraryId.isBlank()) {
            cond = cond.and(Works.WORKS.LIBRARY_ID.eq(libraryId));
        }
        List<WorksRecord> works = writeDsl.selectFrom(Works.WORKS).where(cond).fetch();
        int totalKeys = 0;
        String now = Instant.now().toString();
        for (WorksRecord w : works) {
            totalKeys += reindexWorkOn(writeDsl, w, now);
        }
        int groups = detectGroupsOn(writeDsl, principal, libraryId, null, false).size();
        return new ScanSummary(works.size(), totalKeys, groups);
    }

    @Transactional
    public void reindexWork(String workId) {
        WorksRecord w = writeDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId).and(Works.WORKS.DELETED_AT.isNull()))
                .fetchOne();
        if (w == null) {
            writeDsl.deleteFrom(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                    .where(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID.eq(workId))
                    .execute();
            return;
        }
        reindexWorkOn(writeDsl, w, Instant.now().toString());
    }

    public List<DuplicateGroupView> listGroups(YolkPrincipal principal, String libraryId, String signalFilter, boolean includeDismissed) {
        // Ensure index is populated if works exist but keys table is empty
        Long keyCount = readDsl.selectCount().from(DuplicateBookKeys.DUPLICATE_BOOK_KEYS).fetchOne(0, Long.class);
        if (keyCount == null || keyCount == 0L) {
            Long workCount = readDsl.selectCount().from(Works.WORKS).where(Works.WORKS.DELETED_AT.isNull()).fetchOne(0, Long.class);
            if (workCount != null && workCount > 1) {
                rebuildIndex(principal, libraryId);
            }
        }
        return detectGroupsOn(readDsl, principal, libraryId, signalFilter, includeDismissed);
    }

    public long countOpenGroupsForMetrics() {
        var keys = readDsl.select(
                        DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID,
                        DuplicateBookKeys.DUPLICATE_BOOK_KEYS.SIGNAL_TYPE,
                        DuplicateBookKeys.DUPLICATE_BOOK_KEYS.SIGNAL_KEY)
                .from(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID)
                        .and(Works.WORKS.DELETED_AT.isNull()))
                .fetch();
        Map<String, Set<String>> byKey = new HashMap<>();
        for (var r : keys) {
            byKey.computeIfAbsent(r.value2() + ":" + r.value3(), k -> new HashSet<>()).add(r.value1());
        }
        UnionFind uf = new UnionFind();
        for (Set<String> bucket : byKey.values()) {
            if (bucket.size() < 2) continue;
            String first = null;
            for (String w : bucket) {
                if (first == null) first = w;
                else uf.union(first, w);
            }
        }
        return uf.componentsOfSizeAtLeastTwo().size();
    }

    @Transactional
    public void dismissGroup(YolkPrincipal principal, List<String> workIds, String reason) {
        if (workIds == null || workIds.size() < 2) return;
        List<String> sorted = workIds.stream().distinct().sorted().toList();
        String now = Instant.now().toString();
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                String a = sorted.get(i);
                String b = sorted.get(j);
                String pairKey = a + "::" + b;
                writeDsl.insertInto(DuplicateDismissals.DUPLICATE_DISMISSALS)
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.ID, UUID.randomUUID().toString())
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.USER_ID, principal.userId())
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.PAIR_KEY, pairKey)
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.WORK_ID_A, a)
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.WORK_ID_B, b)
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.REASON, reason)
                        .set(DuplicateDismissals.DUPLICATE_DISMISSALS.CREATED_AT, now)
                        .onConflict(DuplicateDismissals.DUPLICATE_DISMISSALS.USER_ID, DuplicateDismissals.DUPLICATE_DISMISSALS.PAIR_KEY)
                        .doNothing()
                        .execute();
            }
        }
    }

    @Transactional
    public void undismissPair(YolkPrincipal principal, String workIdA, String workIdB) {
        if (workIdA == null || workIdB == null) return;
        String pairKey = workIdA.compareTo(workIdB) <= 0 ? workIdA + "::" + workIdB : workIdB + "::" + workIdA;
        writeDsl.deleteFrom(DuplicateDismissals.DUPLICATE_DISMISSALS)
                .where(DuplicateDismissals.DUPLICATE_DISMISSALS.USER_ID.eq(principal.userId())
                        .and(DuplicateDismissals.DUPLICATE_DISMISSALS.PAIR_KEY.eq(pairKey)))
                .execute();
    }

    int reindexWorkOn(DSLContext dsl, WorksRecord work, String now) {
        dsl.deleteFrom(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                .where(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID.eq(work.getId()))
                .execute();

        record KeySpec(String signal, String key, double confidence) {}
        Set<KeySpec> specs = new LinkedHashSet<>();

        // 1 & 2. ISBN and EXTERNAL_ID from work_identifiers & editions
        var idRows = dsl.select(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE, WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(work.getId()))
                .fetch();
        for (var r : idRows) {
            String type = r.value1() == null ? "" : r.value1().trim().toLowerCase(Locale.ROOT);
            String val = r.value2() == null ? "" : r.value2().trim();
            if (val.isEmpty()) continue;
            if ("isbn13".equals(type) || "isbn10".equals(type) || "isbn".equals(type)) {
                String canonicalIsbn = normalizeIsbnTo13(val);
                if (!canonicalIsbn.isEmpty()) {
                    specs.add(new KeySpec(SIG_ISBN, canonicalIsbn, 1.00));
                }
            } else {
                specs.add(new KeySpec(SIG_EXTERNAL_ID, type + ":" + val.toLowerCase(Locale.ROOT), 0.98));
            }
        }

        var editionRows = dsl.select(Editions.EDITIONS.ISBN13, Editions.EDITIONS.ISBN10, Editions.EDITIONS.ASIN)
                .from(Editions.EDITIONS)
                .where(Editions.EDITIONS.WORK_ID.eq(work.getId()))
                .fetch();
        for (var e : editionRows) {
            for (String rawIsbn : List.of(e.value1() == null ? "" : e.value1(), e.value2() == null ? "" : e.value2())) {
                String canonical = normalizeIsbnTo13(rawIsbn);
                if (!canonical.isEmpty()) specs.add(new KeySpec(SIG_ISBN, canonical, 1.00));
            }
            if (e.value3() != null && !e.value3().isBlank()) {
                specs.add(new KeySpec(SIG_EXTERNAL_ID, "asin:" + e.value3().trim().toLowerCase(Locale.ROOT), 0.98));
            }
        }

        // 3. TITLE_AUTHOR
        String normTitle = TextNormalizer.titleSortKey(work.getTitle());
        List<String> authors = dsl.select(Contributors.CONTRIBUTORS.NORMALIZED_NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(work.getId())
                        .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);
        if (!normTitle.isBlank() && !authors.isEmpty()) {
            specs.add(new KeySpec(SIG_TITLE_AUTHOR, normTitle + "|" + authors.getFirst(), 0.90));
        }

        // 4 & 5. SAME_FOLDER & FILENAME
        List<MediaFilesRecord> files = dsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .fetch();
        for (MediaFilesRecord mf : files) {
            String rel = mf.getRelPath() == null ? "" : mf.getRelPath().replace('\\', '/');
            int slash = rel.lastIndexOf('/');
            if (slash > 0 && work.getLibraryRootId() != null) {
                String folder = rel.substring(0, slash).toLowerCase(Locale.ROOT);
                specs.add(new KeySpec(SIG_SAME_FOLDER, work.getLibraryRootId() + "::" + folder, 0.80));
            }
            String stem = stripExtensions(mf.getFileName());
            String normStem = TextNormalizer.foldForSearch(stem);
            if (normStem.length() >= 4) {
                specs.add(new KeySpec(SIG_FILENAME, normStem, 0.75));
            }
        }

        for (KeySpec ks : specs) {
            dsl.insertInto(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.ID, UUID.randomUUID().toString())
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID, work.getId())
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.SIGNAL_TYPE, ks.signal())
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.SIGNAL_KEY, ks.key())
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.CONFIDENCE, ks.confidence())
                    .set(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.CREATED_AT, now)
                    .onConflictDoNothing()
                    .execute();
        }
        return specs.size();
    }

    private List<DuplicateGroupView> detectGroupsOn(
            DSLContext dsl,
            YolkPrincipal principal,
            String libraryId,
            String signalFilter,
            boolean includeDismissed
    ) {
        org.jooq.Condition workCond = securityScope.visibleWorksCondition(principal);
        if (libraryId != null && !libraryId.isBlank()) {
            workCond = workCond.and(Works.WORKS.LIBRARY_ID.eq(libraryId));
        }

        Map<String, WorksRecord> visibleWorks = dsl.selectFrom(Works.WORKS)
                .where(workCond)
                .fetchMap(Works.WORKS.ID);
        if (visibleWorks.size() < 2) {
            return List.of();
        }

        org.jooq.Condition keyCond = DuplicateBookKeys.DUPLICATE_BOOK_KEYS.WORK_ID.in(visibleWorks.keySet());
        if (signalFilter != null && !signalFilter.isBlank()) {
            keyCond = keyCond.and(DuplicateBookKeys.DUPLICATE_BOOK_KEYS.SIGNAL_TYPE.eq(signalFilter.trim().toUpperCase(Locale.ROOT)));
        }

        var keyRows = dsl.selectFrom(DuplicateBookKeys.DUPLICATE_BOOK_KEYS)
                .where(keyCond)
                .fetch();

        record BucketKey(String signal, String key) {}
        Map<BucketKey, Set<String>> buckets = new LinkedHashMap<>();
        Map<BucketKey, Double> bucketConf = new HashMap<>();
        for (var kr : keyRows) {
            BucketKey bk = new BucketKey(kr.getSignalType(), kr.getSignalKey());
            buckets.computeIfAbsent(bk, k -> new LinkedHashSet<>()).add(kr.getWorkId());
            bucketConf.put(bk, kr.getConfidence() == null ? 0.8 : kr.getConfidence());
        }

        UnionFind uf = new UnionFind();
        Map<String, Set<String>> componentSignals = new HashMap<>();
        Map<String, Set<String>> componentMatchedKeys = new HashMap<>();
        Map<String, Double> componentMaxConf = new HashMap<>();

        List<Map.Entry<BucketKey, Set<String>>> multiBuckets = buckets.entrySet().stream()
                .filter(e -> e.getValue().size() >= 2)
                .toList();

        for (var entry : multiBuckets) {
            String first = null;
            for (String wid : entry.getValue()) {
                if (first == null) first = wid;
                else uf.union(first, wid);
            }
        }

        for (var entry : multiBuckets) {
            String root = uf.find(entry.getValue().iterator().next());
            componentSignals.computeIfAbsent(root, k -> new LinkedHashSet<>()).add(entry.getKey().signal());
            componentMatchedKeys.computeIfAbsent(root, k -> new LinkedHashSet<>())
                    .add(entry.getKey().signal() + ": " + entry.getKey().key());
            double c = bucketConf.getOrDefault(entry.getKey(), 0.8);
            componentMaxConf.merge(root, c, Math::max);
        }

        Set<String> dismissedPairs = new HashSet<>(dsl.select(DuplicateDismissals.DUPLICATE_DISMISSALS.PAIR_KEY)
                .from(DuplicateDismissals.DUPLICATE_DISMISSALS)
                .where(DuplicateDismissals.DUPLICATE_DISMISSALS.USER_ID.eq(principal.userId()))
                .fetchInto(String.class));

        List<DuplicateGroupView> groups = new ArrayList<>();
        for (var comp : uf.componentsOfSizeAtLeastTwo().entrySet()) {
            List<String> memberIds = new ArrayList<>(comp.getValue());
            Collections.sort(memberIds);
            boolean allDismissed = isGroupDismissed(memberIds, dismissedPairs);
            if (allDismissed && !includeDismissed) {
                continue;
            }
            String groupId = KoReaderPartialMd5.computeSha256(String.join("|", memberIds).getBytes(StandardCharsets.UTF_8))
                    .substring(0, 16);
            List<DuplicateWorkItem> items = memberIds.stream()
                    .map(id -> buildWorkItem(dsl, visibleWorks.get(id)))
                    .sorted(Comparator.comparingInt(DuplicateWorkItem::metadataScore).reversed()
                            .thenComparingLong(DuplicateWorkItem::totalSizeBytes).reversed())
                    .toList();
            groups.add(new DuplicateGroupView(
                    groupId,
                    new ArrayList<>(componentSignals.getOrDefault(comp.getKey(), Set.of())),
                    componentMaxConf.getOrDefault(comp.getKey(), 0.75),
                    new ArrayList<>(componentMatchedKeys.getOrDefault(comp.getKey(), Set.of())),
                    allDismissed,
                    items
            ));
        }
        groups.sort(Comparator.comparingDouble(DuplicateGroupView::maxConfidence).reversed()
                .thenComparingInt(g -> -g.members().size()));
        return groups;
    }

    public int computeMetadataScore(DSLContext dsl, WorksRecord w) {
        int score = 0;
        if (w.getDescription() != null && !w.getDescription().isBlank()) score += 2;
        if (w.getBookCoverPath() != null || w.getAudioCoverPath() != null) score += 2;
        if (w.getPublishedYear() != null) score += 1;
        if (w.getPublisher() != null && !w.getPublisher().isBlank()) score += 1;
        if (w.getLanguage() != null && !w.getLanguage().isBlank()) score += 1;
        if (w.getPageCount() != null && w.getPageCount() > 0) score += 1;
        if (w.getFtsAuthorsText() != null && !w.getFtsAuthorsText().isBlank()) score += 1;
        if (dsl.fetchExists(WorkIdentifiers.WORK_IDENTIFIERS, WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(w.getId()))) score += 2;
        if (dsl.fetchExists(WorkSeries.WORK_SERIES, WorkSeries.WORK_SERIES.WORK_ID.eq(w.getId()))) score += 1;
        if (dsl.fetchExists(WorkTaxonomies.WORK_TAXONOMIES, WorkTaxonomies.WORK_TAXONOMIES.WORK_ID.eq(w.getId()))) score += 1;
        return score;
    }

    private DuplicateWorkItem buildWorkItem(DSLContext dsl, WorksRecord w) {
        List<String> authors = dsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(w.getId())
                        .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);

        List<MediaFilesRecord> files = dsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .fetch();

        List<String> formats = files.stream().map(MediaFilesRecord::getFileType).distinct().toList();
        long totalSize = files.stream().mapToLong(f -> f.getSizeBytes() == null ? 0L : f.getSizeBytes()).sum();
        String primaryFileId = files.isEmpty() ? null : files.getFirst().getId();

        return new DuplicateWorkItem(
                w.getId(), w.getLibraryId(), w.getTitle(), authors, formats, files.size(),
                totalSize, computeMetadataScore(dsl, w), primaryFileId, w.getBookCoverHash(), w.getAddedAt()
        );
    }

    private boolean isGroupDismissed(List<String> sortedIds, Set<String> dismissedPairs) {
        for (int i = 0; i < sortedIds.size(); i++) {
            for (int j = i + 1; j < sortedIds.size(); j++) {
                if (!dismissedPairs.contains(sortedIds.get(i) + "::" + sortedIds.get(j))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Converts ISBN-10 to canonical ISBN-13 (with valid check digit) so ISBN-10 and ISBN-13 editions match!
     */
    public static String normalizeIsbnTo13(String raw) {
        if (raw == null) return "";
        String clean = raw.replaceAll("[^0-9Xx]", "").toUpperCase(Locale.ROOT);
        if (clean.matches("^97[89]\\d{10}$")) {
            return clean;
        }
        if (clean.matches("^\\d{9}[0-9X]$")) {
            String core = "978" + clean.substring(0, 9);
            int sum = 0;
            for (int i = 0; i < 12; i++) {
                int d = core.charAt(i) - '0';
                sum += (i % 2 == 0) ? d : d * 3;
            }
            int check = (10 - (sum % 10)) % 10;
            return core + check;
        }
        return "";
    }

    private String stripExtensions(String fileName) {
        if (fileName == null) return "";
        String s = fileName;
        if (s.toLowerCase(Locale.ROOT).endsWith(".kepub.epub")) {
            return s.substring(0, s.length() - ".kepub.epub".length());
        }
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    static final class UnionFind {
        private final Map<String, String> parent = new HashMap<>();

        String find(String x) {
            parent.putIfAbsent(x, x);
            String p = parent.get(x);
            if (!p.equals(x)) {
                p = find(p);
                parent.put(x, p);
            }
            return p;
        }

        void union(String a, String b) {
            String ra = find(a);
            String rb = find(b);
            if (!ra.equals(rb)) {
                if (ra.compareTo(rb) < 0) parent.put(rb, ra);
                else parent.put(ra, rb);
            }
        }

        Map<String, List<String>> componentsOfSizeAtLeastTwo() {
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (String node : parent.keySet()) {
                groups.computeIfAbsent(find(node), k -> new ArrayList<>()).add(node);
            }
            groups.entrySet().removeIf(e -> e.getValue().size() < 2);
            return groups;
        }
    }
}
