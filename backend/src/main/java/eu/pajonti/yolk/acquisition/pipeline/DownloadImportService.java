package eu.pajonti.yolk.acquisition.pipeline;

import eu.pajonti.yolk.acquisition.clients.DownloadClientAdapter;
import eu.pajonti.yolk.acquisition.clients.DownloadClientService;
import eu.pajonti.yolk.acquisition.search.ProfilesService;
import eu.pajonti.yolk.acquisition.search.ReleaseCandidate;
import eu.pajonti.yolk.acquisition.search.ReleaseDecisionEngine;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.DownloadsRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.PendingReleasesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.notifications.NotificationEventType;
import eu.pajonti.yolk.notifications.NotificationOutboxService;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Orchestrates release grabbing, Delay/Freeleech pending queue, post-download validation,
 * 5 placement modes (auto/hardlink/copy/move/external + Pair Gating IMPORT_HELD),
 * catalog upsert via WorkUpsertService, 1-click Reject Import, and blocklist management.
 */
@Service
public class DownloadImportService {

    private static final Logger log = LoggerFactory.getLogger(DownloadImportService.class);

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final DownloadClientService clientService;
    private final DownloadStateMachine stateMachine;
    private final PostDownloadValidator validator;
    private final ReleaseDecisionEngine decisionEngine;
    private final ProfilesService profilesService;
    private final WorkUpsertService workUpsertService;
    private final NotificationOutboxService notificationOutbox;
    private final SettingsRegistry settingsRegistry;
    private final YolkProperties properties;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public DownloadImportService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            DownloadClientService clientService,
            DownloadStateMachine stateMachine,
            PostDownloadValidator validator,
            ReleaseDecisionEngine decisionEngine,
            ProfilesService profilesService,
            WorkUpsertService workUpsertService,
            NotificationOutboxService notificationOutbox,
            SettingsRegistry settingsRegistry,
            YolkProperties properties,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.clientService = clientService;
        this.stateMachine = stateMachine;
        this.validator = validator;
        this.decisionEngine = decisionEngine;
        this.profilesService = profilesService;
        this.workUpsertService = workUpsertService;
        this.notificationOutbox = notificationOutbox;
        this.settingsRegistry = settingsRegistry;
        this.properties = properties;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    public record GrabInput(
            String workId,
            String mediaSlot,
            String indexerId,
            String downloadClientId,
            String protocol,
            String releaseTitle,
            String releaseGuid,
            String downloadUrl,
            String infoHash,
            long sizeBytes,
            String qualityFormat,
            Double score,
            boolean isUpgrade,
            boolean meetsCutoff,
            boolean automatic,
            boolean slskd,
            String slskdUsername,
            List<DownloadClientAdapter.SlskdTransferFile> slskdFiles
    ) {}

    public record GrabOutcome(
            boolean delayed,
            String downloadId,
            String pendingReleaseId,
            String state,
            String message
    ) {}

    public record DownloadView(
            String id, String workId, String workTitle, String mediaSlot,
            String indexerId, String downloadClientId, String protocol,
            String releaseTitle, String releaseGuid, String infoHash,
            String externalId, long sizeBytes, String qualityFormat,
            String state, double progressPercent, String downloadPath,
            String importedFileId, boolean isUpgrade, boolean isSlskd,
            String heldUntil, String stalledSince, String errorMessage,
            String grabbedAt, String completedAt, String importedAt, String updatedAt
    ) {}

    public record PendingReleaseView(
            String id, String workId, String workTitle, String mediaSlot,
            String indexerId, String reason, String releaseTitle, String releaseGuid,
            String protocol, double score, String releaseAfter, String createdAt
    ) {}

    public record BlocklistView(
            String id, String scope, String workId, String workTitle,
            String releaseGuid, String infoHash, String releaseTitle,
            String indexerId, String reason, String createdAt
    ) {}

    public record HistoryView(
            long id, String workId, String workTitle, String downloadId,
            String eventType, String mediaSlot, String releaseTitle,
            String detailsJson, String createdAt
    ) {}

    @Transactional
    public GrabOutcome grabRelease(GrabInput input) {
        if (input.slskd() && input.automatic()) {
            throw new IllegalStateException("slskd transfers are strictly interactive and cannot be auto-grabbed");
        }
        String slot = (input.mediaSlot() == null || input.mediaSlot().isBlank()) ? "EBOOK" : input.mediaSlot().trim().toUpperCase(Locale.ROOT);
        String proto = input.slskd() ? "SOULSEEK" : (input.protocol() == null ? "TORRENT" : input.protocol().trim().toUpperCase(Locale.ROOT));

        // Automatic grab delay profile enforcement
        if (input.automatic() && !input.slskd()) {
            ProfilesService.DelayProfileView delay = profilesService.resolveDefaultDelayProfile();
            int delayMin = "USENET".equals(proto) ? delay.usenetDelayMinutes() : delay.torrentDelayMinutes();
            boolean bypass = delay.bypassIfHighestQuality() && input.meetsCutoff();
            if (delayMin > 0 && !bypass) {
                String pendingId = UUID.randomUUID().toString();
                String now = Instant.now().toString();
                String releaseAfter = Instant.now().plus(delayMin, ChronoUnit.MINUTES).toString();
                writeDsl.insertInto(PendingReleases.PENDING_RELEASES)
                        .set(PendingReleases.PENDING_RELEASES.ID, pendingId)
                        .set(PendingReleases.PENDING_RELEASES.WORK_ID, input.workId())
                        .set(PendingReleases.PENDING_RELEASES.MEDIA_SLOT, slot)
                        .set(PendingReleases.PENDING_RELEASES.INDEXER_ID, input.indexerId())
                        .set(PendingReleases.PENDING_RELEASES.REASON, "DELAY_PROFILE")
                        .set(PendingReleases.PENDING_RELEASES.RELEASE_TITLE, input.releaseTitle())
                        .set(PendingReleases.PENDING_RELEASES.RELEASE_GUID, input.releaseGuid())
                        .set(PendingReleases.PENDING_RELEASES.PROTOCOL, proto)
                        .set(PendingReleases.PENDING_RELEASES.SCORE, input.score() == null ? 0.0 : input.score())
                        .set(PendingReleases.PENDING_RELEASES.RELEASE_JSON, writeJson(input))
                        .set(PendingReleases.PENDING_RELEASES.RELEASE_AFTER, releaseAfter)
                        .set(PendingReleases.PENDING_RELEASES.CREATED_AT, now)
                        .execute();
                return new GrabOutcome(true, null, pendingId, "PENDING_DELAY",
                        "Queued in pending_releases until " + releaseAfter + " (" + delay.name() + ")");
            }
        }

        // Resolve indexer-specific client override & seed limits
        String preferredClientId = input.downloadClientId();
        Double seedRatio = null;
        Integer seedTime = null;
        if (input.indexerId() != null && !input.indexerId().isBlank()) {
            var idx = readDsl.selectFrom(Indexers.INDEXERS).where(Indexers.INDEXERS.ID.eq(input.indexerId())).fetchOne();
            if (idx != null) {
                if (preferredClientId == null) preferredClientId = idx.getDownloadClientId();
                seedRatio = idx.getSeedRatioLimit();
                seedTime = idx.getSeedTimeMinutes();
            }
        }

        DownloadClientAdapter.ClientConfig client = clientService.selectClientForGrab(preferredClientId, proto, slot, input.slskd())
                .orElseThrow(() -> new IllegalStateException("No enabled download client available for protocol " + proto + " / slot " + slot));

        DownloadClientAdapter adapter = clientService.getAdapter(client.clientType());
        DownloadClientAdapter.EnqueueResult enqueued = adapter.enqueue(client, new DownloadClientAdapter.EnqueueRequest(
                input.downloadUrl(), input.releaseTitle(), input.infoHash(),
                client.categoryForSlot(slot), seedRatio, seedTime, input.slskdUsername(), input.slskdFiles()
        ));

        String dlId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Downloads.DOWNLOADS)
                .set(Downloads.DOWNLOADS.ID, dlId)
                .set(Downloads.DOWNLOADS.WORK_ID, input.workId())
                .set(Downloads.DOWNLOADS.MEDIA_SLOT, slot)
                .set(Downloads.DOWNLOADS.INDEXER_ID, input.indexerId())
                .set(Downloads.DOWNLOADS.DOWNLOAD_CLIENT_ID, client.id())
                .set(Downloads.DOWNLOADS.PROTOCOL, proto)
                .set(Downloads.DOWNLOADS.RELEASE_TITLE, input.releaseTitle())
                .set(Downloads.DOWNLOADS.RELEASE_GUID, input.releaseGuid())
                .set(Downloads.DOWNLOADS.INFO_HASH, enqueued.infoHash() != null ? enqueued.infoHash() : input.infoHash())
                .set(Downloads.DOWNLOADS.EXTERNAL_ID, enqueued.externalId())
                .set(Downloads.DOWNLOADS.DOWNLOAD_URL, input.downloadUrl())
                .set(Downloads.DOWNLOADS.SIZE_BYTES, Math.max(0L, input.sizeBytes()))
                .set(Downloads.DOWNLOADS.QUALITY_FORMAT, input.qualityFormat())
                .set(Downloads.DOWNLOADS.STATE, DownloadState.GRABBED.name())
                .set(Downloads.DOWNLOADS.PROGRESS_PERCENT, 0.0)
                .set(Downloads.DOWNLOADS.IS_UPGRADE, input.isUpgrade() ? 1 : 0)
                .set(Downloads.DOWNLOADS.IS_SLSKD, input.slskd() ? 1 : 0)
                .set(Downloads.DOWNLOADS.GRABBED_AT, now)
                .set(Downloads.DOWNLOADS.UPDATED_AT, now)
                .execute();

        stateMachine.recordHistory(input.workId(), dlId, "GRABBED", slot, input.releaseTitle(),
                Map.of("client", client.name(), "protocol", proto, "externalId", enqueued.externalId()));
        auditService.record(AuditAction.RELEASE_GRABBED, "INFO", AuthContext.current().orElse(null),
                "download", dlId, null, null, Map.of("workId", input.workId(), "release", input.releaseTitle()));

        DownloadsRecord rec = writeDsl.selectFrom(Downloads.DOWNLOADS).where(Downloads.DOWNLOADS.ID.eq(dlId)).fetchOne();
        stateMachine.broadcastUpdate(rec);
        return new GrabOutcome(false, dlId, null, DownloadState.GRABBED.name(), "Grabbed via " + client.name());
    }

    @Transactional
    public DownloadsRecord promotePendingRelease(String pendingId) {
        PendingReleasesRecord pr = writeDsl.selectFrom(PendingReleases.PENDING_RELEASES)
                .where(PendingReleases.PENDING_RELEASES.ID.eq(pendingId))
                .fetchOne();
        if (pr == null) throw new IllegalArgumentException("Pending release not found");
        GrabInput stored;
        try {
            stored = objectMapper.readValue(pr.getReleaseJson(), GrabInput.class);
        } catch (Exception e) {
            throw new IllegalStateException("Corrupt pending release payload", e);
        }
        writeDsl.deleteFrom(PendingReleases.PENDING_RELEASES).where(PendingReleases.PENDING_RELEASES.ID.eq(pendingId)).execute();
        GrabInput immediate = new GrabInput(
                stored.workId(), stored.mediaSlot(), stored.indexerId(), stored.downloadClientId(),
                stored.protocol(), stored.releaseTitle(), stored.releaseGuid(), stored.downloadUrl(),
                stored.infoHash(), stored.sizeBytes(), stored.qualityFormat(), stored.score(),
                stored.isUpgrade(), true, false, stored.slskd(), stored.slskdUsername(), stored.slskdFiles()
        );
        GrabOutcome outcome = grabRelease(immediate);
        return writeDsl.selectFrom(Downloads.DOWNLOADS).where(Downloads.DOWNLOADS.ID.eq(outcome.downloadId())).fetchOne();
    }

    /**
     * Runs post-download validation and placement (auto/hardlink/copy/move/external + Pair Gating IMPORT_HELD).
     */
    @Transactional
    public DownloadsRecord importDownload(String downloadId, boolean forceReleaseHold) {
        DownloadsRecord dl = writeDsl.selectFrom(Downloads.DOWNLOADS).where(Downloads.DOWNLOADS.ID.eq(downloadId)).fetchOne();
        if (dl == null) throw new IllegalArgumentException("Download not found: " + downloadId);

        DownloadState current = DownloadState.parse(dl.getState());
        if (current == DownloadState.COMPLETED) {
            stateMachine.transition(downloadId, DownloadState.IMPORT_PENDING, null, null, Map.of());
        }
        stateMachine.transition(downloadId, DownloadState.IMPORTING, null, null, Map.of());

        WorksRecord work = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(dl.getWorkId())).fetchOne();
        if (work == null) {
            return stateMachine.transition(downloadId, DownloadState.IMPORT_FAILED, "FAILED", "Target work no longer exists", Map.of());
        }

        // Resolve local path via client pathRemaps
        String rawPath = dl.getDownloadPath();
        DownloadClientAdapter.ClientConfig clientCfg = null;
        if (dl.getDownloadClientId() != null) {
            try {
                clientCfg = clientService.loadConfig(dl.getDownloadClientId());
                rawPath = DownloadClientAdapter.applyPathRemap(rawPath, clientCfg.pathRemaps());
            } catch (Exception ignored) {}
        }
        if (rawPath == null || rawPath.isBlank()) {
            return failAndNotify(dl, work, DownloadState.IMPORT_FAILED, "Download path is empty");
        }

        ReleaseDecisionEngine.EvaluationContext evalCtx = decisionEngine.loadContextForWork(dl.getWorkId(), dl.getMediaSlot(), false);
        PostDownloadValidator.ValidationResult val = validator.validate(
                Path.of(rawPath), work.getTitle(), evalCtx.authorNamesAndAliases(), work.getLanguage(),
                dl.getMediaSlot(), evalCtx.qualityProfile(), evalCtx.metadataProfile(),
                dl.getIsUpgrade() == 1, dl.getIsSlskd() == 1
        );

        try {
            if (!val.ok()) {
                if (val.blocked()) {
                    addBlocklistEntry(
                            val.blocklistScope() != null ? val.blocklistScope() : "RELEASE",
                            dl.getWorkId(), dl.getReleaseGuid(), dl.getInfoHash(), dl.getReleaseTitle(),
                            dl.getIndexerId(), val.failureReason()
                    );
                    return failAndNotify(dl, work, DownloadState.IMPORT_BLOCKED, val.failureReason());
                }
                return failAndNotify(dl, work, DownloadState.IMPORT_FAILED, val.failureReason());
            }

            if (val.languageCorrected() && val.detectedLanguage() != null) {
                writeDsl.update(Works.WORKS)
                        .set(Works.WORKS.LANGUAGE, val.detectedLanguage())
                        .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                        .where(Works.WORKS.ID.eq(work.getId()))
                        .execute();
                stateMachine.recordHistory(work.getId(), dl.getId(), "LANGUAGE_CORRECTED", dl.getMediaSlot(), dl.getReleaseTitle(),
                        Map.of("oldLanguage", String.valueOf(work.getLanguage()), "newLanguage", val.detectedLanguage()));
            }

            String placementMode = settingsRegistry.getString("acquisition.placement_mode").toLowerCase(Locale.ROOT);
            boolean pairGating = settingsRegistry.getBoolean("acquisition.pair_gating_enabled");

            // External drop folder placement (e.g. Storyteller) with Pair Gating (IMPORT_HELD)
            if ("external".equals(placementMode)) {
                return handleExternalPlacement(dl, work, val, pairGating, forceReleaseHold);
            }

            // Standard library placement (auto / hardlink / copy / move)
            LibraryRootsRecord rootRec = resolveLibraryRoot(work.getLibraryId(), work.getLibraryRootId(), dl.getMediaSlot());
            Path rootDir = rootRec != null
                    ? Path.of(rootRec.getPath()).toAbsolutePath().normalize()
                    : Path.of(properties.librariesDir()).toAbsolutePath().normalize();
            Files.createDirectories(rootDir);

            String authorFolder = sanitizeSegment(evalCtx.authorNamesAndAliases().isEmpty() ? "Unknown Author" : evalCtx.authorNamesAndAliases().getFirst());
            String bookFolder = sanitizeSegment(work.getTitle());
            Path destDir = rootDir.resolve(authorFolder).resolve(bookFolder);
            Files.createDirectories(destDir);

            String effectiveOp = resolvePlacementOp(placementMode, dl.getProtocol());
            List<Path> placedPaths = new ArrayList<>();
            for (Path srcFile : val.mediaFiles()) {
                Path destFile = destDir.resolve(srcFile.getFileName().toString());
                placeFile(srcFile, destFile, effectiveOp);
                placedPaths.add(destFile);
            }

            Path primaryPlaced = placedPaths.getFirst();
            String relPath = rootDir.relativize(primaryPlaced).toString().replace('\\', '/');
            boolean isFolderBased = "AUDIOBOOK".equalsIgnoreCase(dl.getMediaSlot()) && placedPaths.size() > 1;
            workUpsertService.upsertFileWork(
                    work.getLibraryId(),
                    rootRec != null ? rootRec.getId() : null,
                    work.getId(),
                    primaryPlaced,
                    relPath,
                    val.primaryFormat(),
                    dl.getMediaSlot(),
                    "PRIMARY",
                    isFolderBased,
                    val.extractedMetadata()
            );

            String mediaFileId = writeDsl.select(MediaFiles.MEDIA_FILES.ID)
                    .from(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()))
                    .and(MediaFiles.MEDIA_FILES.REL_PATH.eq(relPath))
                    .limit(1)
                    .fetchOneInto(String.class);

            writeDsl.update(Downloads.DOWNLOADS)
                    .set(Downloads.DOWNLOADS.IMPORTED_FILE_ID, mediaFileId)
                    .set(Downloads.DOWNLOADS.QUALITY_FORMAT, val.primaryFormat().name())
                    .set(Downloads.DOWNLOADS.UPDATED_AT, Instant.now().toString())
                    .where(Downloads.DOWNLOADS.ID.eq(downloadId))
                    .execute();

            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.ACQUISITION_STATUS, "IMPORTED")
                    .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                    .where(Works.WORKS.ID.eq(work.getId()))
                    .execute();

            // Optionally remove Usenet job on import (never remove seeding torrents if hardlink mode)
            if (clientCfg != null && clientCfg.removeOnImport() && !"TORRENT".equalsIgnoreCase(dl.getProtocol()) && dl.getExternalId() != null) {
                try {
                    clientService.getAdapter(clientCfg.clientType()).remove(clientCfg, dl.getExternalId(), false);
                } catch (Exception ignored) {}
            }

            String histEvent = dl.getIsUpgrade() == 1 ? "UPGRADED" : "IMPORTED";
            DownloadsRecord finished = stateMachine.transition(downloadId, DownloadState.IMPORTED, histEvent, null,
                    Map.of("placement", effectiveOp, "relPath", relPath, "format", val.primaryFormat().name(), "warnings", val.warnings()));

            auditService.record(AuditAction.DOWNLOAD_IMPORTED, "INFO", AuthContext.current().orElse(null),
                    "download", downloadId, null, null, Map.of("workId", work.getId(), "relPath", relPath, "op", effectiveOp));

            NotificationEventType notifType = dl.getIsUpgrade() == 1 ? NotificationEventType.BOOK_UPGRADED : NotificationEventType.BOOK_IMPORTED;
            notificationOutbox.enqueueOn(writeDsl, notifType,
                    dl.getIsUpgrade() == 1 ? "Livre mis à niveau : {{title}}" : "Livre importé : {{title}}",
                    "{{title}} ({{format}}) a été importé via {{placement}}.",
                    Map.of("title", work.getTitle(), "format", val.primaryFormat().name(), "placement", effectiveOp, "workId", work.getId()));

            // Check if a companion Pair-Gating download was waiting for this slot!
            releaseCompanionHeldDownloads(work.getId(), dl.getMediaSlot());
            return finished;
        } catch (Exception e) {
            log.error("Failed importing download {}: {}", downloadId, e.getMessage(), e);
            return failAndNotify(dl, work, DownloadState.IMPORT_FAILED, e.getMessage());
        } finally {
            cleanupTempDir(val.tempExtractionDir());
        }
    }

    /**
     * 1-Click Reject Import: deletes the imported media file from the library (leaving /downloads seed intact),
     * adds the release to blocklist, and resets the work to WANTED.
     */
    @Transactional
    public void rejectImport(String downloadId, String reason) {
        DownloadsRecord dl = writeDsl.selectFrom(Downloads.DOWNLOADS).where(Downloads.DOWNLOADS.ID.eq(downloadId)).fetchOne();
        if (dl == null) throw new IllegalArgumentException("Download not found: " + downloadId);

        String finalReason = (reason == null || reason.isBlank()) ? "Rejected by administrator" : reason.trim();

        // Remove imported library file (hardlink unlink preserves /downloads seed inode!)
        if (dl.getImportedFileId() != null) {
            var mf = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(dl.getImportedFileId()))
                    .fetchOne();
            if (mf != null) {
                WorksRecord work = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(dl.getWorkId())).fetchOne();
                LibraryRootsRecord rootRec = work != null ? resolveLibraryRoot(work.getLibraryId(), work.getLibraryRootId(), mf.getSlot()) : null;
                Path rootDir = rootRec != null ? Path.of(rootRec.getPath()) : Path.of(properties.librariesDir());
                Path fileToDelete = rootDir.resolve(mf.getRelPath()).normalize();
                if (fileToDelete.startsWith(rootDir.toAbsolutePath().normalize())) {
                    try { Files.deleteIfExists(fileToDelete); } catch (IOException ignored) {}
                }
                writeDsl.deleteFrom(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.ID.eq(mf.getId())).execute();
            }
        }

        addBlocklistEntry("RELEASE", dl.getWorkId(), dl.getReleaseGuid(), dl.getInfoHash(),
                dl.getReleaseTitle(), dl.getIndexerId(), finalReason);

        writeDsl.update(Works.WORKS)
                .set(Works.WORKS.ACQUISITION_STATUS, "WANTED")
                .set(Works.WORKS.UPDATED_AT, Instant.now().toString())
                .where(Works.WORKS.ID.eq(dl.getWorkId()))
                .execute();

        stateMachine.transition(downloadId, DownloadState.FAILED, "REJECTED", finalReason, Map.of("rejected", true));
        auditService.record(AuditAction.IMPORT_REJECTED, "WARN", AuthContext.current().orElse(null),
                "download", downloadId, null, null, Map.of("workId", dl.getWorkId(), "reason", finalReason));
    }

    @Transactional
    public void addBlocklistEntry(String scope, String workId, String releaseGuid, String infoHash, String releaseTitle, String indexerId, String reason) {
        String id = UUID.randomUUID().toString();
        writeDsl.insertInto(Blocklist.BLOCKLIST)
                .set(Blocklist.BLOCKLIST.ID, id)
                .set(Blocklist.BLOCKLIST.SCOPE, "BOOK".equalsIgnoreCase(scope) ? "BOOK" : "RELEASE")
                .set(Blocklist.BLOCKLIST.WORK_ID, workId)
                .set(Blocklist.BLOCKLIST.RELEASE_GUID, releaseGuid)
                .set(Blocklist.BLOCKLIST.INFO_HASH, infoHash == null ? null : infoHash.toLowerCase(Locale.ROOT))
                .set(Blocklist.BLOCKLIST.RELEASE_TITLE, releaseTitle == null ? "Unknown release" : releaseTitle)
                .set(Blocklist.BLOCKLIST.INDEXER_ID, indexerId)
                .set(Blocklist.BLOCKLIST.REASON, reason == null ? "Blocklisted" : reason)
                .set(Blocklist.BLOCKLIST.CREATED_AT, Instant.now().toString())
                .execute();
        auditService.record(AuditAction.BLOCKLIST_UPDATED, "INFO", AuthContext.current().orElse(null),
                "blocklist", id, null, null, Map.of("scope", scope, "release", String.valueOf(releaseTitle)));
    }

    @Transactional
    public void deleteBlocklistEntry(String id) {
        writeDsl.deleteFrom(Blocklist.BLOCKLIST).where(Blocklist.BLOCKLIST.ID.eq(id)).execute();
    }

    @Transactional
    public void deletePendingRelease(String id) {
        writeDsl.deleteFrom(PendingReleases.PENDING_RELEASES).where(PendingReleases.PENDING_RELEASES.ID.eq(id)).execute();
    }

    // ==================== Queries ====================

    public List<DownloadView> listDownloads(String stateFilter, int limit) {
        int cap = Math.clamp(limit <= 0 ? 100 : limit, 1, 500);
        var query = readDsl.select(Downloads.DOWNLOADS.fields())
                .select(Works.WORKS.TITLE)
                .from(Downloads.DOWNLOADS)
                .leftJoin(Works.WORKS).on(Works.WORKS.ID.eq(Downloads.DOWNLOADS.WORK_ID));
        var cond = (stateFilter != null && !stateFilter.isBlank())
                ? Downloads.DOWNLOADS.STATE.eq(stateFilter.trim().toUpperCase(Locale.ROOT))
                : org.jooq.impl.DSL.trueCondition();
        return query.where(cond)
                .orderBy(Downloads.DOWNLOADS.UPDATED_AT.desc())
                .limit(cap)
                .fetch(r -> {
                    DownloadsRecord d = r.into(Downloads.DOWNLOADS);
                    return new DownloadView(
                            d.getId(), d.getWorkId(), r.get(Works.WORKS.TITLE), d.getMediaSlot(),
                            d.getIndexerId(), d.getDownloadClientId(), d.getProtocol(),
                            d.getReleaseTitle(), d.getReleaseGuid(), d.getInfoHash(), d.getExternalId(),
                            d.getSizeBytes() == null ? 0L : d.getSizeBytes(), d.getQualityFormat(),
                            d.getState(), d.getProgressPercent() == null ? 0.0 : d.getProgressPercent(),
                            d.getDownloadPath(), d.getImportedFileId(), d.getIsUpgrade() == 1, d.getIsSlskd() == 1,
                            d.getHeldUntil(), d.getStalledSince(), d.getErrorMessage(),
                            d.getGrabbedAt(), d.getCompletedAt(), d.getImportedAt(), d.getUpdatedAt()
                    );
                });
    }

    public List<PendingReleaseView> listPendingReleases() {
        return readDsl.select(PendingReleases.PENDING_RELEASES.fields())
                .select(Works.WORKS.TITLE)
                .from(PendingReleases.PENDING_RELEASES)
                .leftJoin(Works.WORKS).on(Works.WORKS.ID.eq(PendingReleases.PENDING_RELEASES.WORK_ID))
                .orderBy(PendingReleases.PENDING_RELEASES.RELEASE_AFTER.asc())
                .fetch(r -> {
                    PendingReleasesRecord p = r.into(PendingReleases.PENDING_RELEASES);
                    return new PendingReleaseView(
                            p.getId(), p.getWorkId(), r.get(Works.WORKS.TITLE), p.getMediaSlot(),
                            p.getIndexerId(), p.getReason(), p.getReleaseTitle(), p.getReleaseGuid(),
                            p.getProtocol(), p.getScore() == null ? 0.0 : p.getScore(), p.getReleaseAfter(), p.getCreatedAt()
                    );
                });
    }

    public List<BlocklistView> listBlocklist(int limit) {
        int cap = Math.clamp(limit <= 0 ? 100 : limit, 1, 500);
        return readDsl.select(Blocklist.BLOCKLIST.fields())
                .select(Works.WORKS.TITLE)
                .from(Blocklist.BLOCKLIST)
                .leftJoin(Works.WORKS).on(Works.WORKS.ID.eq(Blocklist.BLOCKLIST.WORK_ID))
                .orderBy(Blocklist.BLOCKLIST.CREATED_AT.desc())
                .limit(cap)
                .fetch(r -> {
                    var b = r.into(Blocklist.BLOCKLIST);
                    return new BlocklistView(
                            b.getId(), b.getScope(), b.getWorkId(), r.get(Works.WORKS.TITLE),
                            b.getReleaseGuid(), b.getInfoHash(), b.getReleaseTitle(),
                            b.getIndexerId(), b.getReason(), b.getCreatedAt()
                    );
                });
    }

    public List<HistoryView> listHistory(String workId, int limit) {
        int cap = Math.clamp(limit <= 0 ? 100 : limit, 1, 500);
        var cond = (workId != null && !workId.isBlank())
                ? AcquisitionHistory.ACQUISITION_HISTORY.WORK_ID.eq(workId)
                : org.jooq.impl.DSL.trueCondition();
        return readDsl.select(AcquisitionHistory.ACQUISITION_HISTORY.fields())
                .select(Works.WORKS.TITLE)
                .from(AcquisitionHistory.ACQUISITION_HISTORY)
                .leftJoin(Works.WORKS).on(Works.WORKS.ID.eq(AcquisitionHistory.ACQUISITION_HISTORY.WORK_ID))
                .where(cond)
                .orderBy(AcquisitionHistory.ACQUISITION_HISTORY.CREATED_AT.desc())
                .limit(cap)
                .fetch(r -> {
                    var h = r.into(AcquisitionHistory.ACQUISITION_HISTORY);
                    return new HistoryView(
                            h.getId(), h.getWorkId(), r.get(Works.WORKS.TITLE), h.getDownloadId(),
                            h.getEventType(), h.getMediaSlot(), h.getReleaseTitle(),
                            h.getDetailsJson(), h.getCreatedAt()
                    );
                });
    }

    // ==================== Helpers ====================

    private DownloadsRecord handleExternalPlacement(
            DownloadsRecord dl, WorksRecord work, PostDownloadValidator.ValidationResult val,
            boolean pairGating, boolean forceReleaseHold
    ) throws IOException {
        String companionSlot = "AUDIOBOOK".equalsIgnoreCase(dl.getMediaSlot()) ? "EBOOK" : "AUDIOBOOK";
        if (pairGating && !forceReleaseHold && !hasCompanionReady(work.getId(), companionSlot)) {
            int timeoutHours = settingsRegistry.getInt("acquisition.pair_gating_timeout_hours");
            String heldUntil = Instant.now().plus(timeoutHours, ChronoUnit.HOURS).toString();
            writeDsl.update(Downloads.DOWNLOADS)
                    .set(Downloads.DOWNLOADS.HELD_UNTIL, heldUntil)
                    .set(Downloads.DOWNLOADS.HELD_PAYLOAD_JSON, writeJson(Map.of("waitingForSlot", companionSlot)))
                    .set(Downloads.DOWNLOADS.UPDATED_AT, Instant.now().toString())
                    .where(Downloads.DOWNLOADS.ID.eq(dl.getId()))
                    .execute();
            return stateMachine.transition(dl.getId(), DownloadState.IMPORT_HELD, "HELD",
                    "Pair Gating: waiting for companion " + companionSlot + " until " + heldUntil,
                    Map.of("waitingForSlot", companionSlot, "heldUntil", heldUntil));
        }

        String extDirCfg = settingsRegistry.getString("acquisition.external_drop_dir");
        Path extBase = (extDirCfg != null && !extDirCfg.isBlank())
                ? Path.of(extDirCfg).toAbsolutePath().normalize()
                : Path.of(properties.ingestDir()).toAbsolutePath().normalize();
        Path destDir = extBase.resolve(sanitizeSegment(work.getTitle()));
        Files.createDirectories(destDir);
        for (Path src : val.mediaFiles()) {
            placeFile(src, destDir.resolve(src.getFileName().toString()), "copy");
        }
        DownloadsRecord res = stateMachine.transition(dl.getId(), DownloadState.IMPORT_EXTERNAL, "IMPORTED", null,
                Map.of("externalDir", destDir.toString()));
        releaseCompanionHeldDownloads(work.getId(), dl.getMediaSlot());
        return res;
    }

    private boolean hasCompanionReady(String workId, String companionSlot) {
        Integer mediaCount = writeDsl.selectCount()
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.eq(companionSlot))
                .fetchOneInto(Integer.class);
        if (mediaCount != null && mediaCount > 0) return true;
        Integer heldCount = writeDsl.selectCount()
                .from(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.WORK_ID.eq(workId))
                .and(Downloads.DOWNLOADS.MEDIA_SLOT.eq(companionSlot))
                .and(Downloads.DOWNLOADS.STATE.in(DownloadState.IMPORT_HELD.name(), DownloadState.IMPORTED.name(), DownloadState.IMPORT_EXTERNAL.name()))
                .fetchOneInto(Integer.class);
        return heldCount != null && heldCount > 0;
    }

    private void releaseCompanionHeldDownloads(String workId, String justCompletedSlot) {
        List<DownloadsRecord> held = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.WORK_ID.eq(workId))
                .and(Downloads.DOWNLOADS.MEDIA_SLOT.ne(justCompletedSlot))
                .and(Downloads.DOWNLOADS.STATE.eq(DownloadState.IMPORT_HELD.name()))
                .fetch();
        for (DownloadsRecord h : held) {
            stateMachine.recordHistory(workId, h.getId(), "RELEASED", h.getMediaSlot(), h.getReleaseTitle(),
                    Map.of("releasedByCompanionSlot", justCompletedSlot));
            importDownload(h.getId(), true);
        }
    }

    private DownloadsRecord failAndNotify(DownloadsRecord dl, WorksRecord work, DownloadState failState, String message) {
        DownloadsRecord updated = stateMachine.transition(dl.getId(), failState,
                failState == DownloadState.IMPORT_BLOCKED ? "IMPORT_BLOCKED" : "FAILED", message, Map.of("reason", message));
        notificationOutbox.enqueueOn(writeDsl, NotificationEventType.DOWNLOAD_FAILED,
                "Échec import : {{title}}",
                "{{title}} ({{state}}) : {{reason}}",
                Map.of("title", work.getTitle(), "state", failState.name(), "reason", message));
        return updated;
    }

    private String resolvePlacementOp(String placementMode, String protocol) {
        return switch (placementMode) {
            case "hardlink" -> "hardlink";
            case "copy" -> "copy";
            case "move" -> "move";
            default -> "TORRENT".equalsIgnoreCase(protocol) ? "hardlink" : "move";
        };
    }

    private void placeFile(Path src, Path dst, String op) throws IOException {
        Files.createDirectories(dst.getParent());
        Files.deleteIfExists(dst);
        switch (op) {
            case "hardlink" -> {
                try {
                    Files.createLink(dst, src);
                } catch (IOException | UnsupportedOperationException e) {
                    log.warn("Hardlink failed ({} -> {}), falling back to copy: {}", src, dst, e.getMessage());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            case "move" -> {
                try {
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    Files.deleteIfExists(src);
                }
            }
            default -> Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private LibraryRootsRecord resolveLibraryRoot(String libraryId, String libraryRootId, String slot) {
        if (libraryRootId != null) {
            LibraryRootsRecord exact = writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                    .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(libraryRootId))
                    .fetchOne();
            if (exact != null) return exact;
        }
        return writeDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(libraryId))
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc())
                .limit(1)
                .fetchOne();
    }

    private static String sanitizeSegment(String s) {
        if (s == null || s.isBlank()) return "Unknown";
        String clean = s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return clean.isEmpty() ? "Unknown" : clean.substring(0, Math.min(clean.length(), 120));
    }

    private static void cleanupTempDir(Path tempDir) {
        if (tempDir == null || !Files.exists(tempDir)) return;
        try (var walk = Files.walk(tempDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
