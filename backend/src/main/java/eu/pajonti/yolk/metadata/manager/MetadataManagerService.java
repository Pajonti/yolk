package eu.pajonti.yolk.metadata.manager;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.jooq.tables.ContributorAliases;
import eu.pajonti.yolk.jooq.tables.ContributorIdentifiers;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.SeriesAliases;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.WorkTaxonomies;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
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
 * 8-Axis Metadata Manager (REQ-03-06):
 * Axes: AUTHORS, NARRATORS, SERIES, CATEGORIES, TAGS, MOODS, PUBLISHERS, LANGUAGES.
 * Operations: List, Select Similar (Levenshtein + diacritic folding), Merge, Rename, Split, Delete, Author Relink.
 */
@Service
public class MetadataManagerService {

    public static final Set<String> VALID_AXES = Set.of(
            "AUTHORS", "NARRATORS", "SERIES", "CATEGORIES", "TAGS", "MOODS", "PUBLISHERS", "LANGUAGES"
    );

    public record EntityItemView(
            String id,
            String axis,
            String name,
            String normalizedName,
            long workCount
    ) {}

    public record SimilarClusterView(
            String axis,
            double similarity,
            EntityItemView suggestedTarget,
            List<EntityItemView> members
    ) {}

    public record MergeRequest(String targetId, List<String> sourceIds) {}
    public record RenameRequest(String id, String newName) {}
    public record SplitRequest(String id, List<String> newNames, String delimiter) {}
    public record RelinkAuthorRequest(String targetContributorId, String newAuthorName, List<String> workIds) {}

    public record MutationResult(
            String axis,
            String action,
            int affectedEntities,
            int affectedWorks
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final WorkUpsertService workUpsert;
    private final CatalogService catalogService;
    private final AuditService audit;

    public MetadataManagerService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            WorkUpsertService workUpsert,
            CatalogService catalogService,
            AuditService audit
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.workUpsert = workUpsert;
        this.catalogService = catalogService;
        this.audit = audit;
    }

    public List<EntityItemView> listEntities(YolkPrincipal principal, String rawAxis, String query) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        String needle = query == null ? "" : TextNormalizer.foldForSearch(query);
        List<EntityItemView> all = fetchEntitiesOn(readDsl, axis);
        if (needle.isEmpty()) return all;
        return all.stream()
                .filter(e -> e.normalizedName().contains(needle) || e.name().toLowerCase(Locale.ROOT).contains(query.trim().toLowerCase(Locale.ROOT)))
                .toList();
    }

    /**
     * Select Similar engine combining diacritic-folded equality, compact alnum equality ("Sci-Fi" == "SciFi")
     * and normalized Levenshtein similarity >= threshold (default 0.78).
     */
    public List<SimilarClusterView> findSimilar(YolkPrincipal principal, String rawAxis, double threshold) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        double minSim = Math.max(0.5, Math.min(0.99, threshold));
        List<EntityItemView> items = fetchEntitiesOn(readDsl, axis);
        if (items.size() < 2) return List.of();

        int n = items.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        double[] bestPairSim = new double[n];

        for (int i = 0; i < n; i++) {
            String ni = items.get(i).normalizedName();
            String ci = ni.replace(" ", "");
            if (ci.length() < 2) continue;
            for (int j = i + 1; j < n; j++) {
                String nj = items.get(j).normalizedName();
                String cj = nj.replace(" ", "");
                if (cj.length() < 2) continue;
                double sim = computeSimilarity(ni, nj, ci, cj);
                if (sim >= minSim) {
                    int ri = ufFind(parent, i);
                    int rj = ufFind(parent, j);
                    if (ri != rj) {
                        parent[rj] = ri;
                        bestPairSim[ri] = Math.max(bestPairSim[ri], Math.max(bestPairSim[rj], sim));
                    } else {
                        bestPairSim[ri] = Math.max(bestPairSim[ri], sim);
                    }
                }
            }
        }

        Map<Integer, List<EntityItemView>> clusters = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            clusters.computeIfAbsent(ufFind(parent, i), k -> new ArrayList<>()).add(items.get(i));
        }

        List<SimilarClusterView> out = new ArrayList<>();
        for (var entry : clusters.entrySet()) {
            List<EntityItemView> members = entry.getValue();
            if (members.size() < 2) continue;
            members.sort(Comparator.comparingLong(EntityItemView::workCount).reversed().thenComparing(EntityItemView::name));
            out.add(new SimilarClusterView(axis, round2(bestPairSim[entry.getKey()]), members.getFirst(), members));
        }
        out.sort(Comparator.comparingDouble(SimilarClusterView::similarity).reversed());
        return out;
    }

    @Transactional
    public MutationResult merge(YolkPrincipal principal, String rawAxis, MergeRequest req, String ip, String ua) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        if (req == null || req.targetId() == null || req.targetId().isBlank() || req.sourceIds() == null || req.sourceIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "targetId and sourceIds are required");
        }
        List<String> sources = req.sourceIds().stream()
                .filter(s -> s != null && !s.isBlank() && !s.equals(req.targetId()))
                .distinct()
                .toList();
        if (sources.isEmpty()) {
            return new MutationResult(axis, "MERGE", 0, 0);
        }

        Set<String> affectedWorks = new LinkedHashSet<>();
        String now = Instant.now().toString();

        switch (axis) {
            case "AUTHORS", "NARRATORS" -> {
                var target = writeDsl.selectFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(req.targetId())).fetchOne();
                if (target == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target contributor not found");
                for (String srcId : sources) {
                    var src = writeDsl.selectFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(srcId)).fetchOne();
                    if (src == null) continue;
                    var links = writeDsl.selectFrom(WorkContributors.WORK_CONTRIBUTORS)
                            .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(srcId))
                            .fetch();
                    for (var link : links) {
                        affectedWorks.add(link.getWorkId());
                        writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                                .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, link.getWorkId())
                                .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, target.getId())
                                .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, link.getRole())
                                .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, link.getSortOrder())
                                .onConflictDoNothing()
                                .execute();
                    }
                    // Preserve source name as alias on target
                    writeDsl.insertInto(ContributorAliases.CONTRIBUTOR_ALIASES)
                            .set(ContributorAliases.CONTRIBUTOR_ALIASES.ID, UUID.randomUUID().toString())
                            .set(ContributorAliases.CONTRIBUTOR_ALIASES.CONTRIBUTOR_ID, target.getId())
                            .set(ContributorAliases.CONTRIBUTOR_ALIASES.ALIAS_NAME, src.getName())
                            .set(ContributorAliases.CONTRIBUTOR_ALIASES.NORMALIZED_ALIAS, src.getNormalizedName())
                            .set(ContributorAliases.CONTRIBUTOR_ALIASES.CREATED_AT, now)
                            .onConflictDoNothing()
                            .execute();
                    // Copy external identifiers
                    for (var cid : writeDsl.selectFrom(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS)
                            .where(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.CONTRIBUTOR_ID.eq(srcId)).fetch()) {
                        writeDsl.insertInto(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS)
                                .set(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.ID, UUID.randomUUID().toString())
                                .set(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.CONTRIBUTOR_ID, target.getId())
                                .set(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.PROVIDER_TYPE, cid.getProviderType())
                                .set(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.EXTERNAL_ID, cid.getExternalId())
                                .set(ContributorIdentifiers.CONTRIBUTOR_IDENTIFIERS.CREATED_AT, now)
                                .onConflictDoNothing()
                                .execute();
                    }
                    writeDsl.deleteFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(srcId)).execute();
                }
            }
            case "SERIES" -> {
                var target = writeDsl.selectFrom(Series.SERIES).where(Series.SERIES.ID.eq(req.targetId())).fetchOne();
                if (target == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target series not found");
                for (String srcId : sources) {
                    var src = writeDsl.selectFrom(Series.SERIES).where(Series.SERIES.ID.eq(srcId)).fetchOne();
                    if (src == null) continue;
                    var links = writeDsl.selectFrom(WorkSeries.WORK_SERIES)
                            .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(srcId)).fetch();
                    for (var link : links) {
                        affectedWorks.add(link.getWorkId());
                        writeDsl.insertInto(WorkSeries.WORK_SERIES)
                                .set(WorkSeries.WORK_SERIES.WORK_ID, link.getWorkId())
                                .set(WorkSeries.WORK_SERIES.SERIES_ID, target.getId())
                                .set(WorkSeries.WORK_SERIES.POSITION_STR, link.getPositionStr())
                                .set(WorkSeries.WORK_SERIES.POSITION_NUM, link.getPositionNum())
                                .set(WorkSeries.WORK_SERIES.SOURCE, link.getSource())
                                .onConflictDoNothing()
                                .execute();
                    }
                    writeDsl.insertInto(SeriesAliases.SERIES_ALIASES)
                            .set(SeriesAliases.SERIES_ALIASES.ID, UUID.randomUUID().toString())
                            .set(SeriesAliases.SERIES_ALIASES.SERIES_ID, target.getId())
                            .set(SeriesAliases.SERIES_ALIASES.ALIAS_TITLE, src.getTitle())
                            .set(SeriesAliases.SERIES_ALIASES.NORMALIZED_ALIAS, src.getNormalizedTitle())
                            .set(SeriesAliases.SERIES_ALIASES.CREATED_AT, now)
                            .onConflictDoNothing()
                            .execute();
                    writeDsl.deleteFrom(Series.SERIES).where(Series.SERIES.ID.eq(srcId)).execute();
                }
            }
            case "CATEGORIES", "TAGS", "MOODS" -> {
                var target = writeDsl.selectFrom(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.ID.eq(req.targetId())).fetchOne();
                if (target == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target taxonomy not found");
                for (String srcId : sources) {
                    var links = writeDsl.select(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID)
                            .from(WorkTaxonomies.WORK_TAXONOMIES)
                            .where(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(srcId))
                            .fetchInto(String.class);
                    for (String wid : links) {
                        affectedWorks.add(wid);
                        writeDsl.insertInto(WorkTaxonomies.WORK_TAXONOMIES)
                                .set(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID, wid)
                                .set(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID, target.getId())
                                .onConflictDoNothing()
                                .execute();
                    }
                    writeDsl.deleteFrom(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.ID.eq(srcId)).execute();
                }
            }
            case "PUBLISHERS" -> {
                List<String> wids = writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.PUBLISHER.in(sources).and(Works.WORKS.DELETED_AT.isNull()))
                        .fetchInto(String.class);
                affectedWorks.addAll(wids);
                writeDsl.update(Works.WORKS)
                        .set(Works.WORKS.PUBLISHER, req.targetId())
                        .set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.PUBLISHER.in(sources))
                        .execute();
            }
            case "LANGUAGES" -> {
                List<String> wids = writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.LANGUAGE.in(sources).and(Works.WORKS.DELETED_AT.isNull()))
                        .fetchInto(String.class);
                affectedWorks.addAll(wids);
                writeDsl.update(Works.WORKS)
                        .set(Works.WORKS.LANGUAGE, req.targetId())
                        .set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.LANGUAGE.in(sources))
                        .execute();
            }
        }

        for (String wid : affectedWorks) {
            workUpsert.refreshFtsSummaryColumnsOn(writeDsl, wid);
        }
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.METADATA_ENTITIES_MERGED, "INFO", principal, axis, req.targetId(), ip, ua, Map.of(
                "sourcesMerged", sources.size(),
                "affectedWorks", affectedWorks.size()
        ));
        return new MutationResult(axis, "MERGE", sources.size(), affectedWorks.size());
    }

    @Transactional
    public MutationResult rename(YolkPrincipal principal, String rawAxis, RenameRequest req, String ip, String ua) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        if (req == null || req.id() == null || req.newName() == null || req.newName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "id and newName are required");
        }
        String clean = TextNormalizer.toCanonicalNfc(req.newName());
        String norm = TextNormalizer.foldForSearch(clean);
        String now = Instant.now().toString();
        Set<String> affectedWorks = new LinkedHashSet<>();

        switch (axis) {
            case "AUTHORS", "NARRATORS" -> {
                String kind = "AUTHORS".equals(axis) ? "AUTHOR" : "NARRATOR";
                String collision = writeDsl.select(Contributors.CONTRIBUTORS.ID).from(Contributors.CONTRIBUTORS)
                        .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm)
                                .and(Contributors.CONTRIBUTORS.KIND.eq(kind))
                                .and(Contributors.CONTRIBUTORS.ID.ne(req.id())))
                        .fetchOneInto(String.class);
                if (collision != null) {
                    return merge(principal, axis, new MergeRequest(collision, List.of(req.id())), ip, ua);
                }
                affectedWorks.addAll(writeDsl.select(WorkContributors.WORK_CONTRIBUTORS.WORK_ID)
                        .from(WorkContributors.WORK_CONTRIBUTORS)
                        .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(req.id()))
                        .fetchInto(String.class));
                writeDsl.update(Contributors.CONTRIBUTORS)
                        .set(Contributors.CONTRIBUTORS.NAME, clean)
                        .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(clean))
                        .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                        .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                        .where(Contributors.CONTRIBUTORS.ID.eq(req.id()))
                        .execute();
            }
            case "SERIES" -> {
                String collision = writeDsl.select(Series.SERIES.ID).from(Series.SERIES)
                        .where(Series.SERIES.NORMALIZED_TITLE.eq(norm).and(Series.SERIES.ID.ne(req.id())))
                        .fetchOneInto(String.class);
                if (collision != null) {
                    return merge(principal, axis, new MergeRequest(collision, List.of(req.id())), ip, ua);
                }
                affectedWorks.addAll(writeDsl.select(WorkSeries.WORK_SERIES.WORK_ID)
                        .from(WorkSeries.WORK_SERIES)
                        .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(req.id()))
                        .fetchInto(String.class));
                writeDsl.update(Series.SERIES)
                        .set(Series.SERIES.TITLE, clean)
                        .set(Series.SERIES.SORT_TITLE, TextNormalizer.titleSortKey(clean))
                        .set(Series.SERIES.NORMALIZED_TITLE, norm)
                        .set(Series.SERIES.UPDATED_AT, now)
                        .where(Series.SERIES.ID.eq(req.id()))
                        .execute();
            }
            case "CATEGORIES", "TAGS", "MOODS" -> {
                String kind = taxonomyKindForAxis(axis);
                String collision = writeDsl.select(Taxonomies.TAXONOMIES.ID).from(Taxonomies.TAXONOMIES)
                        .where(Taxonomies.TAXONOMIES.KIND.eq(kind)
                                .and(Taxonomies.TAXONOMIES.NORMALIZED_NAME.eq(norm))
                                .and(Taxonomies.TAXONOMIES.ID.ne(req.id())))
                        .fetchOneInto(String.class);
                if (collision != null) {
                    return merge(principal, axis, new MergeRequest(collision, List.of(req.id())), ip, ua);
                }
                affectedWorks.addAll(writeDsl.select(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID)
                        .from(WorkTaxonomies.WORK_TAXONOMIES)
                        .where(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(req.id()))
                        .fetchInto(String.class));
                writeDsl.update(Taxonomies.TAXONOMIES)
                        .set(Taxonomies.TAXONOMIES.NAME, clean)
                        .set(Taxonomies.TAXONOMIES.NORMALIZED_NAME, norm)
                        .where(Taxonomies.TAXONOMIES.ID.eq(req.id()))
                        .execute();
            }
            case "PUBLISHERS" -> {
                affectedWorks.addAll(writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.PUBLISHER.eq(req.id())).fetchInto(String.class));
                writeDsl.update(Works.WORKS).set(Works.WORKS.PUBLISHER, clean).set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.PUBLISHER.eq(req.id())).execute();
            }
            case "LANGUAGES" -> {
                affectedWorks.addAll(writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.LANGUAGE.eq(req.id())).fetchInto(String.class));
                writeDsl.update(Works.WORKS).set(Works.WORKS.LANGUAGE, clean).set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.LANGUAGE.eq(req.id())).execute();
            }
        }

        for (String wid : affectedWorks) workUpsert.refreshFtsSummaryColumnsOn(writeDsl, wid);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        return new MutationResult(axis, "RENAME", 1, affectedWorks.size());
    }

    /**
     * Split a combined entity (e.g. "Frank Herbert & Brian Herbert" or "Sci-Fi / Fantasy") into distinct entities.
     */
    @Transactional
    public MutationResult split(YolkPrincipal principal, String rawAxis, SplitRequest req, String ip, String ua) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        if (req == null || req.id() == null || req.id().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "id is required");
        }
        String now = Instant.now().toString();
        Set<String> affectedWorks = new LinkedHashSet<>();

        List<String> targetNames = req.newNames() != null && !req.newNames().isEmpty()
                ? req.newNames().stream().map(String::trim).filter(s -> !s.isEmpty()).distinct().toList()
                : splitByDelimiter(resolveEntityName(axis, req.id()), req.delimiter());
        if (targetNames.size() < 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Split requires at least 2 distinct resulting names");
        }

        switch (axis) {
            case "AUTHORS", "NARRATORS" -> {
                String kind = "AUTHORS".equals(axis) ? "AUTHOR" : "NARRATOR";
                var links = writeDsl.selectFrom(WorkContributors.WORK_CONTRIBUTORS)
                        .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(req.id()))
                        .fetch();
                for (var link : links) {
                    affectedWorks.add(link.getWorkId());
                    int order = link.getSortOrder();
                    for (String name : targetNames) {
                        workUpsert.linkContributorOn(writeDsl, link.getWorkId(), name, kind, link.getRole(), order++, now);
                    }
                }
                writeDsl.deleteFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(req.id())).execute();
            }
            case "CATEGORIES", "TAGS", "MOODS" -> {
                String kind = taxonomyKindForAxis(axis);
                List<String> wids = writeDsl.select(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID)
                        .from(WorkTaxonomies.WORK_TAXONOMIES)
                        .where(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(req.id()))
                        .fetchInto(String.class);
                for (String wid : wids) {
                    affectedWorks.add(wid);
                    for (String name : targetNames) {
                        workUpsert.linkTaxonomyOn(writeDsl, wid, kind, name, now);
                    }
                }
                writeDsl.deleteFrom(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.ID.eq(req.id())).execute();
            }
            case "SERIES" -> {
                var links = writeDsl.selectFrom(WorkSeries.WORK_SERIES)
                        .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(req.id())).fetch();
                for (var link : links) {
                    affectedWorks.add(link.getWorkId());
                    for (String name : targetNames) {
                        workUpsert.linkSeriesOn(writeDsl, link.getWorkId(), name, link.getPositionStr(), link.getPositionNum(), "LOCAL", now);
                    }
                }
                writeDsl.deleteFrom(Series.SERIES).where(Series.SERIES.ID.eq(req.id())).execute();
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Split is not supported on scalar axis: " + axis);
        }

        for (String wid : affectedWorks) workUpsert.refreshFtsSummaryColumnsOn(writeDsl, wid);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.METADATA_ENTITIES_MERGED, "INFO", principal, axis, req.id(), ip, ua, Map.of(
                "action", "SPLIT",
                "newNames", targetNames,
                "affectedWorks", affectedWorks.size()
        ));
        return new MutationResult(axis, "SPLIT", targetNames.size(), affectedWorks.size());
    }

    @Transactional
    public MutationResult deleteEntity(YolkPrincipal principal, String rawAxis, String id, String ip, String ua) {
        requireEditPermission(principal);
        String axis = normalizeAxis(rawAxis);
        Set<String> affectedWorks = new LinkedHashSet<>();
        String now = Instant.now().toString();

        switch (axis) {
            case "AUTHORS", "NARRATORS" -> {
                affectedWorks.addAll(writeDsl.select(WorkContributors.WORK_CONTRIBUTORS.WORK_ID)
                        .from(WorkContributors.WORK_CONTRIBUTORS)
                        .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(id)).fetchInto(String.class));
                writeDsl.deleteFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(id)).execute();
            }
            case "SERIES" -> {
                affectedWorks.addAll(writeDsl.select(WorkSeries.WORK_SERIES.WORK_ID)
                        .from(WorkSeries.WORK_SERIES)
                        .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(id)).fetchInto(String.class));
                writeDsl.deleteFrom(Series.SERIES).where(Series.SERIES.ID.eq(id)).execute();
            }
            case "CATEGORIES", "TAGS", "MOODS" -> {
                affectedWorks.addAll(writeDsl.select(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID)
                        .from(WorkTaxonomies.WORK_TAXONOMIES)
                        .where(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(id)).fetchInto(String.class));
                writeDsl.deleteFrom(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.ID.eq(id)).execute();
            }
            case "PUBLISHERS" -> {
                affectedWorks.addAll(writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.PUBLISHER.eq(id)).fetchInto(String.class));
                writeDsl.update(Works.WORKS).set(Works.WORKS.PUBLISHER, (String) null).set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.PUBLISHER.eq(id)).execute();
            }
            case "LANGUAGES" -> {
                affectedWorks.addAll(writeDsl.select(Works.WORKS.ID).from(Works.WORKS)
                        .where(Works.WORKS.LANGUAGE.eq(id)).fetchInto(String.class));
                writeDsl.update(Works.WORKS).set(Works.WORKS.LANGUAGE, (String) null).set(Works.WORKS.UPDATED_AT, now)
                        .where(Works.WORKS.LANGUAGE.eq(id)).execute();
            }
        }

        for (String wid : affectedWorks) workUpsert.refreshFtsSummaryColumnsOn(writeDsl, wid);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        return new MutationResult(axis, "DELETE", 1, affectedWorks.size());
    }

    /**
     * Author Relink: re-assigns selected works (or all works) from contributorId to another existing or new author.
     */
    @Transactional
    public MutationResult relinkAuthor(YolkPrincipal principal, String contributorId, RelinkAuthorRequest req, String ip, String ua) {
        requireEditPermission(principal);
        if (req == null || ((req.targetContributorId() == null || req.targetContributorId().isBlank())
                && (req.newAuthorName() == null || req.newAuthorName().isBlank()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "targetContributorId or newAuthorName is required");
        }
        String now = Instant.now().toString();
        String targetId = req.targetContributorId();
        if (targetId == null || targetId.isBlank()) {
            String clean = TextNormalizer.toCanonicalNfc(req.newAuthorName());
            String norm = TextNormalizer.foldForSearch(clean);
            targetId = writeDsl.select(Contributors.CONTRIBUTORS.ID).from(Contributors.CONTRIBUTORS)
                    .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm).and(Contributors.CONTRIBUTORS.KIND.eq("AUTHOR")))
                    .fetchOneInto(String.class);
            if (targetId == null) {
                targetId = UUID.randomUUID().toString();
                writeDsl.insertInto(Contributors.CONTRIBUTORS)
                        .set(Contributors.CONTRIBUTORS.ID, targetId)
                        .set(Contributors.CONTRIBUTORS.NAME, clean)
                        .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(clean))
                        .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                        .set(Contributors.CONTRIBUTORS.KIND, "AUTHOR")
                        .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                        .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                        .execute();
            }
        }

        org.jooq.Condition cond = WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(contributorId);
        if (req.workIds() != null && !req.workIds().isEmpty()) {
            cond = cond.and(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.in(req.workIds()));
        }
        var links = writeDsl.selectFrom(WorkContributors.WORK_CONTRIBUTORS).where(cond).fetch();
        Set<String> affectedWorks = new LinkedHashSet<>();
        for (var link : links) {
            affectedWorks.add(link.getWorkId());
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, link.getWorkId())
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, targetId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, link.getRole())
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, link.getSortOrder())
                    .onConflictDoNothing()
                    .execute();
            writeDsl.deleteFrom(WorkContributors.WORK_CONTRIBUTORS)
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(link.getWorkId())
                            .and(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(contributorId))
                            .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq(link.getRole())))
                    .execute();
        }
        for (String wid : affectedWorks) workUpsert.refreshFtsSummaryColumnsOn(writeDsl, wid);
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        return new MutationResult("AUTHORS", "RELINK", 1, affectedWorks.size());
    }

    private List<EntityItemView> fetchEntitiesOn(DSLContext dsl, String axis) {
        return switch (axis) {
            case "AUTHORS", "NARRATORS" -> {
                String kind = "AUTHORS".equals(axis) ? "AUTHOR" : "NARRATOR";
                yield dsl.select(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.NORMALIZED_NAME,
                                DSL.countDistinct(WorkContributors.WORK_CONTRIBUTORS.WORK_ID))
                        .from(Contributors.CONTRIBUTORS)
                        .leftJoin(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                        .where(Contributors.CONTRIBUTORS.KIND.eq(kind))
                        .groupBy(Contributors.CONTRIBUTORS.ID, Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.NORMALIZED_NAME)
                        .orderBy(Contributors.CONTRIBUTORS.NAME.asc())
                        .fetch(r -> new EntityItemView(r.value1(), axis, r.value2(), r.value3(), r.value4()));
            }
            case "SERIES" -> dsl.select(Series.SERIES.ID, Series.SERIES.TITLE, Series.SERIES.NORMALIZED_TITLE,
                            DSL.countDistinct(WorkSeries.WORK_SERIES.WORK_ID))
                    .from(Series.SERIES)
                    .leftJoin(WorkSeries.WORK_SERIES).on(WorkSeries.WORK_SERIES.SERIES_ID.eq(Series.SERIES.ID))
                    .groupBy(Series.SERIES.ID, Series.SERIES.TITLE, Series.SERIES.NORMALIZED_TITLE)
                    .orderBy(Series.SERIES.TITLE.asc())
                    .fetch(r -> new EntityItemView(r.value1(), axis, r.value2(), r.value3(), r.value4()));
            case "CATEGORIES", "TAGS", "MOODS" -> {
                String kind = taxonomyKindForAxis(axis);
                yield dsl.select(Taxonomies.TAXONOMIES.ID, Taxonomies.TAXONOMIES.NAME, Taxonomies.TAXONOMIES.NORMALIZED_NAME,
                                DSL.countDistinct(WorkTaxonomies.WORK_TAXONOMIES.WORK_ID))
                        .from(Taxonomies.TAXONOMIES)
                        .leftJoin(WorkTaxonomies.WORK_TAXONOMIES).on(WorkTaxonomies.WORK_TAXONOMIES.TAXONOMY_ID.eq(Taxonomies.TAXONOMIES.ID))
                        .where(Taxonomies.TAXONOMIES.KIND.eq(kind))
                        .groupBy(Taxonomies.TAXONOMIES.ID, Taxonomies.TAXONOMIES.NAME, Taxonomies.TAXONOMIES.NORMALIZED_NAME)
                        .orderBy(Taxonomies.TAXONOMIES.NAME.asc())
                        .fetch(r -> new EntityItemView(r.value1(), axis, r.value2(), r.value3(), r.value4()));
            }
            case "PUBLISHERS" -> dsl.select(Works.WORKS.PUBLISHER, DSL.count())
                    .from(Works.WORKS)
                    .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.PUBLISHER.isNotNull()).and(Works.WORKS.PUBLISHER.ne("")))
                    .groupBy(Works.WORKS.PUBLISHER)
                    .orderBy(Works.WORKS.PUBLISHER.asc())
                    .fetch(r -> new EntityItemView(r.value1(), axis, r.value1(), TextNormalizer.foldForSearch(r.value1()), r.value2()));
            case "LANGUAGES" -> dsl.select(Works.WORKS.LANGUAGE, DSL.count())
                    .from(Works.WORKS)
                    .where(Works.WORKS.DELETED_AT.isNull().and(Works.WORKS.LANGUAGE.isNotNull()).and(Works.WORKS.LANGUAGE.ne("")))
                    .groupBy(Works.WORKS.LANGUAGE)
                    .orderBy(Works.WORKS.LANGUAGE.asc())
                    .fetch(r -> new EntityItemView(r.value1(), axis, r.value1(), TextNormalizer.foldForSearch(r.value1()), r.value2()));
            default -> List.of();
        };
    }

    private String resolveEntityName(String axis, String id) {
        return switch (axis) {
            case "AUTHORS", "NARRATORS" -> writeDsl.select(Contributors.CONTRIBUTORS.NAME).from(Contributors.CONTRIBUTORS)
                    .where(Contributors.CONTRIBUTORS.ID.eq(id)).fetchOneInto(String.class);
            case "SERIES" -> writeDsl.select(Series.SERIES.TITLE).from(Series.SERIES)
                    .where(Series.SERIES.ID.eq(id)).fetchOneInto(String.class);
            case "CATEGORIES", "TAGS", "MOODS" -> writeDsl.select(Taxonomies.TAXONOMIES.NAME).from(Taxonomies.TAXONOMIES)
                    .where(Taxonomies.TAXONOMIES.ID.eq(id)).fetchOneInto(String.class);
            default -> id;
        };
    }

    private List<String> splitByDelimiter(String raw, String delimiter) {
        if (raw == null || raw.isBlank()) return List.of();
        String regex = (delimiter != null && !delimiter.isBlank())
                ? java.util.regex.Pattern.quote(delimiter)
                : "\\s*(?:&|/|;|,|\\band\\b|\\bet\\b)\\s*";
        return java.util.Arrays.stream(raw.split(regex))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    public static double computeSimilarity(String a, String b, String compactA, String compactB) {
        if (a.equals(b) || compactA.equals(compactB)) return 1.0;
        int maxLen = Math.max(compactA.length(), compactB.length());
        if (maxLen == 0) return 0.0;
        int dist = levenshtein(compactA, compactB);
        return 1.0 - ((double) dist / maxLen);
    }

    private static int levenshtein(String s1, String s2) {
        int m = s1.length(), n = s2.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char c1 = s1.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = (c1 == s2.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }

    private int ufFind(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private String normalizeAxis(String raw) {
        if (raw == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Axis is required");
        String a = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_AXES.contains(a)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported metadata axis: " + raw);
        }
        return a;
    }

    private String taxonomyKindForAxis(String axis) {
        return switch (axis) {
            case "CATEGORIES" -> "CATEGORY";
            case "TAGS" -> "TAG";
            case "MOODS" -> "MOOD";
            default -> throw new IllegalArgumentException("Not a taxonomy axis: " + axis);
        };
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private void requireEditPermission(YolkPrincipal principal) {
        if (principal == null || (!principal.has(Permission.CAN_EDIT_METADATA) && !principal.has(Permission.CAN_MANAGE_LIBRARY))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_EDIT_METADATA permission");
        }
    }
}
