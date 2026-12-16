package eu.pajonti.yolk.acquisition.pipeline;

import eu.pajonti.yolk.acquisition.clients.DownloadClientAdapter;
import eu.pajonti.yolk.acquisition.clients.DownloadClientService;
import eu.pajonti.yolk.jooq.tables.Downloads;
import eu.pajonti.yolk.jooq.tables.PendingReleases;
import eu.pajonti.yolk.jooq.tables.records.DownloadsRecord;
import eu.pajonti.yolk.jooq.tables.records.PendingReleasesRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Background acquisition orchestrator:
 * - Polls download clients every 15s for GRABBED / DOWNLOADING progress & completion
 * - Runs stall detection every 5m with a >50% global outage guard preventing mass false failures
 * - Distinguishes magnet metadata stalls (METADATA_STALL) from hard client failures
 * - Promotes due pending_releases (DelayProfile) and releases expired IMPORT_HELD Pair-Gating downloads
 */
@Service
public class DownloadMonitorService {

    private static final Logger log = LoggerFactory.getLogger(DownloadMonitorService.class);

    private final DSLContext writeDsl;
    private final DownloadClientService clientService;
    private final DownloadStateMachine stateMachine;
    private final DownloadImportService importService;
    private final SettingsRegistry settingsRegistry;

    public DownloadMonitorService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            DownloadClientService clientService,
            DownloadStateMachine stateMachine,
            DownloadImportService importService,
            SettingsRegistry settingsRegistry
    ) {
        this.writeDsl = writeDsl;
        this.clientService = clientService;
        this.stateMachine = stateMachine;
        this.importService = importService;
        this.settingsRegistry = settingsRegistry;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    public void scheduledPoll() {
        if (!settingsRegistry.getBoolean("acquisition.enabled")) return;
        pollActiveDownloads();
        promoteDuePendingReleases();
        releaseExpiredPairHolds();
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    public void scheduledStallCheck() {
        if (!settingsRegistry.getBoolean("acquisition.enabled")) return;
        evaluateStalledDownloads();
    }

    public int pollActiveDownloads() {
        List<DownloadsRecord> active = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.STATE.in(DownloadState.GRABBED.name(), DownloadState.DOWNLOADING.name()))
                .fetch();
        if (active.isEmpty()) return 0;

        // Group active downloads by clientId
        Map<String, List<DownloadsRecord>> byClient = new LinkedHashMap<>();
        for (DownloadsRecord d : active) {
            if (d.getDownloadClientId() != null) {
                byClient.computeIfAbsent(d.getDownloadClientId(), k -> new ArrayList<>()).add(d);
            }
        }

        int processed = 0;
        for (var entry : byClient.entrySet()) {
            String clientId = entry.getKey();
            List<DownloadsRecord> dls = entry.getValue();
            List<DownloadClientAdapter.RemoteDownload> remoteItems;
            try {
                var cfg = clientService.loadConfig(clientId);
                remoteItems = clientService.getAdapter(cfg.clientType()).listDownloads(cfg, null);
            } catch (Exception e) {
                log.debug("Download client {} unreachable during poll: {}", clientId, e.getMessage());
                continue;
            }

            Map<String, DownloadClientAdapter.RemoteDownload> byExtId = new HashMap<>();
            Map<String, DownloadClientAdapter.RemoteDownload> byHash = new HashMap<>();
            for (var r : remoteItems) {
                if (r.externalId() != null) byExtId.put(r.externalId().toLowerCase(Locale.ROOT), r);
                if (r.infoHash() != null) byHash.put(r.infoHash().toLowerCase(Locale.ROOT), r);
            }

            for (DownloadsRecord dl : dls) {
                DownloadClientAdapter.RemoteDownload match = null;
                if (dl.getExternalId() != null) match = byExtId.get(dl.getExternalId().toLowerCase(Locale.ROOT));
                if (match == null && dl.getInfoHash() != null) match = byHash.get(dl.getInfoHash().toLowerCase(Locale.ROOT));
                if (match == null) continue;

                processed++;
                applyRemoteStatus(dl, match);
            }
        }
        return processed;
    }

    private void applyRemoteStatus(DownloadsRecord dl, DownloadClientAdapter.RemoteDownload remote) {
        String now = Instant.now().toString();
        double prevPct = dl.getProgressPercent() == null ? 0.0 : dl.getProgressPercent();
        double newPct = Math.max(0.0, Math.min(100.0, remote.progressPercent()));
        boolean madeProgress = newPct > prevPct + 0.1;

        String stalledSince = dl.getStalledSince();
        if (madeProgress || "COMPLETED".equals(remote.remoteStatus())) {
            stalledSince = null;
        } else if (("METADATA_STALL".equals(remote.remoteStatus()) || "DOWNLOADING".equals(remote.remoteStatus())) && stalledSince == null) {
            stalledSince = now;
        }

        writeDsl.update(Downloads.DOWNLOADS)
                .set(Downloads.DOWNLOADS.PROGRESS_PERCENT, newPct)
                .set(Downloads.DOWNLOADS.DOWNLOAD_PATH, remote.contentPath() != null ? remote.contentPath() : dl.getDownloadPath())
                .set(Downloads.DOWNLOADS.STALLED_SINCE, stalledSince)
                .set(Downloads.DOWNLOADS.UPDATED_AT, now)
                .where(Downloads.DOWNLOADS.ID.eq(dl.getId()))
                .execute();

        switch (remote.remoteStatus()) {
            case "COMPLETED" -> {
                stateMachine.transition(dl.getId(), DownloadState.COMPLETED, null, null, Map.of());
                importService.importDownload(dl.getId(), false);
            }
            case "FAILED" -> {
                importService.addBlocklistEntry("RELEASE", dl.getWorkId(), dl.getReleaseGuid(), dl.getInfoHash(),
                        dl.getReleaseTitle(), dl.getIndexerId(),
                        remote.errorMessage() != null ? remote.errorMessage() : "Client reported FAILED");
                stateMachine.transition(dl.getId(), DownloadState.FAILED, "FAILED",
                        remote.errorMessage() != null ? remote.errorMessage() : "Download failed in client", Map.of());
            }
            case "METADATA_STALL" -> {
                stateMachine.transition(dl.getId(), DownloadState.DOWNLOADING, null,
                        "Magnet metadata stall (waiting for peers)", Map.of());
            }
            default -> {
                if (DownloadState.GRABBED.name().equals(dl.getState())) {
                    stateMachine.transition(dl.getId(), DownloadState.DOWNLOADING, null, null, Map.of());
                }
            }
        }
    }

    /**
     * Evaluates stalled downloads with a >50% global outage guard:
     * If more than 50% of active downloads (>= 2 total) are simultaneously stalled, assume a global
     * VPN/ISP/tracker outage and DO NOT fail/blocklist them.
     */
    public record StallCheckResult(int activeTotal, int stalledCandidates, boolean globalOutageGuardTriggered, int failedCount) {}

    public StallCheckResult evaluateStalledDownloads() {
        List<DownloadsRecord> active = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.STATE.in(DownloadState.GRABBED.name(), DownloadState.DOWNLOADING.name()))
                .fetch();
        if (active.isEmpty()) return new StallCheckResult(0, 0, false, 0);

        int timeoutMin = settingsRegistry.getInt("acquisition.stall_timeout_minutes");
        Instant threshold = Instant.now().minus(timeoutMin, ChronoUnit.MINUTES);

        List<DownloadsRecord> stalled = active.stream()
                .filter(d -> d.getStalledSince() != null && Instant.parse(d.getStalledSince()).isBefore(threshold))
                .toList();

        if (stalled.isEmpty()) {
            return new StallCheckResult(active.size(), 0, false, 0);
        }

        // >50% Global Outage Guard
        if (active.size() >= 2 && (double) stalled.size() / active.size() > 0.5) {
            log.warn("Global stall outage guard triggered: {}/{} active downloads stalled simultaneously; skipping auto-fail.",
                    stalled.size(), active.size());
            return new StallCheckResult(active.size(), stalled.size(), true, 0);
        }

        int failed = 0;
        for (DownloadsRecord d : stalled) {
            boolean isMagnetMeta = d.getErrorMessage() != null && d.getErrorMessage().toLowerCase(Locale.ROOT).contains("metadata");
            String reason = isMagnetMeta
                    ? "Magnet metadata stall exceeded " + timeoutMin + "m"
                    : "Download stalled with no progress for " + timeoutMin + "m";
            importService.addBlocklistEntry("RELEASE", d.getWorkId(), d.getReleaseGuid(), d.getInfoHash(),
                    d.getReleaseTitle(), d.getIndexerId(), reason);
            stateMachine.transition(d.getId(), DownloadState.FAILED, "FAILED", reason, Map.of("stalled", true, "magnetMetadataStall", isMagnetMeta));
            failed++;
        }
        return new StallCheckResult(active.size(), stalled.size(), false, failed);
    }

    public int promoteDuePendingReleases() {
        String now = Instant.now().toString();
        List<PendingReleasesRecord> due = writeDsl.selectFrom(PendingReleases.PENDING_RELEASES)
                .where(PendingReleases.PENDING_RELEASES.RELEASE_AFTER.le(now))
                .fetch();
        int count = 0;
        for (PendingReleasesRecord pr : due) {
            try {
                importService.promotePendingRelease(pr.getId());
                count++;
            } catch (Exception e) {
                log.warn("Failed promoting pending release {}: {}", pr.getId(), e.getMessage());
            }
        }
        return count;
    }

    public int releaseExpiredPairHolds() {
        String now = Instant.now().toString();
        List<DownloadsRecord> expired = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.STATE.eq(DownloadState.IMPORT_HELD.name()))
                .and(Downloads.DOWNLOADS.HELD_UNTIL.le(now))
                .fetch();
        int count = 0;
        for (DownloadsRecord dl : expired) {
            try {
                stateMachine.recordHistory(dl.getWorkId(), dl.getId(), "RELEASED", dl.getMediaSlot(), dl.getReleaseTitle(),
                        Map.of("reason", "Pair gating timeout expired"));
                importService.importDownload(dl.getId(), true);
                count++;
            } catch (Exception e) {
                log.warn("Failed releasing held download {}: {}", dl.getId(), e.getMessage());
            }
        }
        return count;
    }
}
