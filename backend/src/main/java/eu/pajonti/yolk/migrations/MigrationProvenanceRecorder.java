package eu.pajonti.yolk.migrations;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.Blocklist;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.CustomFieldDefs;
import eu.pajonti.yolk.jooq.tables.DownloadClients;
import eu.pajonti.yolk.jooq.tables.Indexers;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.MigrationProvenance;
import eu.pajonti.yolk.jooq.tables.MigrationRuns;
import eu.pajonti.yolk.jooq.tables.NotebookEntries;
import eu.pajonti.yolk.jooq.tables.Podcasts;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.Shelves;
import eu.pajonti.yolk.jooq.tables.Taxonomies;
import eu.pajonti.yolk.jooq.tables.UnmatchedUnits;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.jooq.tables.WorkCustomValues;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.MigrationProvenanceRecord;
import eu.pajonti.yolk.jooq.tables.records.MigrationRunsRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Granular Migration Provenance Journal & Reverse-Order Rollback Engine (REQ-02-05).
 * Every CREATED entity is deleted in reverse seq_order; every UPDATED entity is restored from snapshot_before_json.
 */
@Component
public class MigrationProvenanceRecorder {

    public record RollbackPreview(
            String runId,
            String sourceType,
            String status,
            int totalEntries,
            int toDeleteCount,
            int toRestoreCount,
            Map<String, Integer> deletesByEntityType,
            Map<String, Integer> restoresByEntityType
    ) {}

    public record RollbackResult(
            String runId,
            String status,
            int deletedCount,
            int restoredCount,
            String rolledBackAt
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogService catalogService;
    private final CoverStorageService coverStorage;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    public MigrationProvenanceRecorder(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogService catalogService,
            CoverStorageService coverStorage,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.catalogService = catalogService;
        this.coverStorage = coverStorage;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public Session startSession(String runId) {
        Integer maxSeq = writeDsl.select(org.jooq.impl.DSL.max(MigrationProvenance.MIGRATION_PROVENANCE.SEQ_ORDER))
                .from(MigrationProvenance.MIGRATION_PROVENANCE)
                .where(MigrationProvenance.MIGRATION_PROVENANCE.MIGRATION_RUN_ID.eq(runId))
                .fetchOne(0, Integer.class);
        return new Session(runId, new AtomicInteger(maxSeq == null ? 0 : maxSeq));
    }

    public final class Session {
        private final String runId;
        private final AtomicInteger seq;

        Session(String runId, AtomicInteger seq) {
            this.runId = runId;
            this.seq = seq;
        }

        public void recordCreated(String entityType, String entityId) {
            insertRow(runId, seq.incrementAndGet(), entityType, entityId, "CREATED", null);
        }

        public void recordUpdated(String entityType, String entityId, Map<String, Object> beforeSnapshot) {
            insertRow(runId, seq.incrementAndGet(), entityType, entityId, "UPDATED", writeJson(beforeSnapshot));
        }
    }

    private void insertRow(String runId, int seqOrder, String entityType, String entityId, String action, String snapshotJson) {
        writeDsl.insertInto(MigrationProvenance.MIGRATION_PROVENANCE)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.ID, UUID.randomUUID().toString())
                .set(MigrationProvenance.MIGRATION_PROVENANCE.MIGRATION_RUN_ID, runId)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.SEQ_ORDER, seqOrder)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.ENTITY_TYPE, entityType)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.ENTITY_ID, entityId)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.ACTION, action)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.SNAPSHOT_BEFORE_JSON, snapshotJson)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.ROLLED_BACK, 0)
                .set(MigrationProvenance.MIGRATION_PROVENANCE.CREATED_AT, Instant.now().toString())
                .execute();
    }

    public RollbackPreview previewRollback(String runId) {
        MigrationRunsRecord run = readDsl.selectFrom(MigrationRuns.MIGRATION_RUNS)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .fetchOne();
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Migration run not found");
        }
        List<MigrationProvenanceRecord> rows = readDsl.selectFrom(MigrationProvenance.MIGRATION_PROVENANCE)
                .where(MigrationProvenance.MIGRATION_PROVENANCE.MIGRATION_RUN_ID.eq(runId)
                        .and(MigrationProvenance.MIGRATION_PROVENANCE.ROLLED_BACK.eq(0)))
                .orderBy(MigrationProvenance.MIGRATION_PROVENANCE.SEQ_ORDER.desc())
                .fetch();

        Map<String, Integer> deletes = new LinkedHashMap<>();
        Map<String, Integer> restores = new LinkedHashMap<>();
        int toDelete = 0;
        int toRestore = 0;
        for (var r : rows) {
            if ("CREATED".equals(r.getAction())) {
                toDelete++;
                deletes.merge(r.getEntityType(), 1, Integer::sum);
            } else {
                toRestore++;
                restores.merge(r.getEntityType(), 1, Integer::sum);
            }
        }
        return new RollbackPreview(runId, run.getSourceType(), run.getStatus(), rows.size(), toDelete, toRestore, deletes, restores);
    }

    @Transactional
    public RollbackResult executeRollback(YolkPrincipal principal, String runId, String ip, String ua) {
        MigrationRunsRecord run = writeDsl.selectFrom(MigrationRuns.MIGRATION_RUNS)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .fetchOne();
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Migration run not found");
        }
        if ("ROLLED_BACK".equals(run.getStatus())) {
            return new RollbackResult(runId, "ROLLED_BACK", 0, 0, run.getRolledBackAt());
        }

        List<MigrationProvenanceRecord> rows = writeDsl.selectFrom(MigrationProvenance.MIGRATION_PROVENANCE)
                .where(MigrationProvenance.MIGRATION_PROVENANCE.MIGRATION_RUN_ID.eq(runId)
                        .and(MigrationProvenance.MIGRATION_PROVENANCE.ROLLED_BACK.eq(0)))
                .orderBy(MigrationProvenance.MIGRATION_PROVENANCE.SEQ_ORDER.desc())
                .fetch();

        int deleted = 0;
        int restored = 0;
        String now = Instant.now().toString();

        for (MigrationProvenanceRecord row : rows) {
            if ("CREATED".equals(row.getAction())) {
                if (deleteCreatedEntity(row.getEntityType(), row.getEntityId())) {
                    deleted++;
                }
            } else if ("UPDATED".equals(row.getAction())) {
                if (restoreUpdatedEntity(row.getEntityType(), row.getEntityId(), parseMap(row.getSnapshotBeforeJson()), now)) {
                    restored++;
                }
            }
            writeDsl.update(MigrationProvenance.MIGRATION_PROVENANCE)
                    .set(MigrationProvenance.MIGRATION_PROVENANCE.ROLLED_BACK, 1)
                    .where(MigrationProvenance.MIGRATION_PROVENANCE.ID.eq(row.getId()))
                    .execute();
        }

        writeDsl.update(MigrationRuns.MIGRATION_RUNS)
                .set(MigrationRuns.MIGRATION_RUNS.STATUS, "ROLLED_BACK")
                .set(MigrationRuns.MIGRATION_RUNS.ROLLED_BACK_AT, now)
                .set(MigrationRuns.MIGRATION_RUNS.UPDATED_AT, now)
                .where(MigrationRuns.MIGRATION_RUNS.ID.eq(runId))
                .execute();

        catalogService.invalidateMagicShelfCachesOn(writeDsl);
        audit.record(AuditAction.MIGRATION_ROLLED_BACK, "WARN", principal, "MIGRATION_RUN", runId, ip, ua, Map.of(
                "sourceType", run.getSourceType(),
                "deletedCount", deleted,
                "restoredCount", restored
        ));
        return new RollbackResult(runId, "ROLLED_BACK", deleted, restored, now);
    }

    private boolean deleteCreatedEntity(String type, String id) {
        return switch (type) {
            case "WORK" -> {
                coverStorage.deleteWorkCovers(id);
                yield writeDsl.deleteFrom(Works.WORKS).where(Works.WORKS.ID.eq(id)).execute() > 0;
            }
            case "MEDIA_FILE" -> writeDsl.deleteFrom(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.ID.eq(id)).execute() > 0;
            case "CONTRIBUTOR" -> writeDsl.deleteFrom(Contributors.CONTRIBUTORS).where(Contributors.CONTRIBUTORS.ID.eq(id)).execute() > 0;
            case "SERIES" -> writeDsl.deleteFrom(Series.SERIES).where(Series.SERIES.ID.eq(id)).execute() > 0;
            case "TAXONOMY" -> writeDsl.deleteFrom(Taxonomies.TAXONOMIES).where(Taxonomies.TAXONOMIES.ID.eq(id)).execute() > 0;
            case "SHELF" -> writeDsl.deleteFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(id)).execute() > 0;
            case "SHELF_ITEM" -> {
                String[] parts = id.split("::", 2);
                yield parts.length == 2 && writeDsl.deleteFrom(ShelfItems.SHELF_ITEMS)
                        .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(parts[0]).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(parts[1])))
                        .execute() > 0;
            }
            case "PROGRESS" -> {
                String[] parts = id.split("::", 2);
                yield parts.length == 2 && writeDsl.deleteFrom(UserWorkProgress.USER_WORK_PROGRESS)
                        .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(parts[0]).and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(parts[1])))
                        .execute() > 0;
            }
            case "NOTEBOOK_ENTRY" -> writeDsl.deleteFrom(NotebookEntries.NOTEBOOK_ENTRIES).where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(id)).execute() > 0;
            case "CUSTOM_FIELD_DEF" -> writeDsl.deleteFrom(CustomFieldDefs.CUSTOM_FIELD_DEFS).where(CustomFieldDefs.CUSTOM_FIELD_DEFS.ID.eq(id)).execute() > 0;
            case "CUSTOM_FIELD_VALUE" -> {
                String[] parts = id.split("::", 2);
                yield parts.length == 2 && writeDsl.deleteFrom(WorkCustomValues.WORK_CUSTOM_VALUES)
                        .where(WorkCustomValues.WORK_CUSTOM_VALUES.WORK_ID.eq(parts[0]).and(WorkCustomValues.WORK_CUSTOM_VALUES.FIELD_ID.eq(parts[1])))
                        .execute() > 0;
            }
            case "INDEXER" -> writeDsl.deleteFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(id)).execute() > 0;
            case "DOWNLOAD_CLIENT" -> writeDsl.deleteFrom(DownloadClients.DOWNLOAD_CLIENTS).where(DownloadClients.DOWNLOAD_CLIENTS.ID.eq(id)).execute() > 0;
            case "BLOCKLIST" -> writeDsl.deleteFrom(Blocklist.BLOCKLIST).where(Blocklist.BLOCKLIST.ID.eq(id)).execute() > 0;
            case "PODCAST" -> writeDsl.deleteFrom(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(id)).execute() > 0;
            default -> false;
        };
    }

    private boolean restoreUpdatedEntity(String type, String id, Map<String, Object> snap, String now) {
        if (snap == null || snap.isEmpty()) return false;
        return switch (type) {
            case "PROGRESS" -> {
                String[] parts = id.split("::", 2);
                if (parts.length != 2) yield false;
                yield writeDsl.update(UserWorkProgress.USER_WORK_PROGRESS)
                        .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, asStr(snap.get("readStatus"), "UNSET"))
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, asDouble(snap.get("personalRating")))
                        .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, asDoubleOrZero(snap.get("progressPercent")))
                        .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, asStr(snap.get("dateFinished"), null))
                        .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                        .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(parts[0])
                                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(parts[1])))
                        .execute() > 0;
            }
            case "CONTRIBUTOR" -> writeDsl.update(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.MONITORED, asInt(snap.get("monitored"), 0))
                    .set(Contributors.CONTRIBUTORS.MONITOR_MODE, asStr(snap.get("monitorMode"), "none"))
                    .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, asStr(snap.get("preferredMediaMode"), "EBOOK"))
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .where(Contributors.CONTRIBUTORS.ID.eq(id))
                    .execute() > 0;
            case "UNMATCHED_UNIT" -> {
                // Re-insert deleted unmatched_unit row on adoption undo!
                writeDsl.insertInto(UnmatchedUnits.UNMATCHED_UNITS)
                        .set(UnmatchedUnits.UNMATCHED_UNITS.ID, id)
                        .set(UnmatchedUnits.UNMATCHED_UNITS.LIBRARY_ID, asStr(snap.get("libraryId"), ""))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.PATH, asStr(snap.get("path"), ""))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.MEDIA_TYPE, asStr(snap.get("mediaType"), "BOOK"))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.GUESSED_AUTHOR, asStr(snap.get("guessedAuthor"), null))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.GUESSED_TITLE, asStr(snap.get("guessedTitle"), null))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.SERIES_HINT, asStr(snap.get("seriesHint"), null))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.IS_IGNORED, asInt(snap.get("isIgnored"), 0))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.CREATED_AT, asStr(snap.get("createdAt"), now))
                        .set(UnmatchedUnits.UNMATCHED_UNITS.UPDATED_AT, now)
                        .onConflictDoNothing()
                        .execute();
                yield true;
            }
            default -> false;
        };
    }

    private String asStr(Object o, String fallback) {
        return o == null ? fallback : String.valueOf(o);
    }

    private Integer asInt(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return fallback;
        }
    }

    private Double asDouble(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Exception e) {
            return null;
        }
    }

    private double asDoubleOrZero(Object o) {
        Double d = asDouble(o);
        return d == null ? 0.0 : d;
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
