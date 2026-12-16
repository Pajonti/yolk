package eu.pajonti.yolk.acquisition.pipeline;

import eu.pajonti.yolk.jooq.tables.AcquisitionHistory;
import eu.pajonti.yolk.jooq.tables.Downloads;
import eu.pajonti.yolk.jooq.tables.records.DownloadsRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Enforces the 11-state Download FSM transitions, writes immutable acquisition_history entries,
 * and broadcasts real-time WebSocket DOWNLOAD_UPDATED events.
 */
@Service
public class DownloadStateMachine {

    private final DSLContext writeDsl;
    private final RealtimeEventBus eventBus;
    private final ObjectMapper objectMapper;

    public DownloadStateMachine(
            @Qualifier("writeDsl") DSLContext writeDsl,
            RealtimeEventBus eventBus,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.eventBus = eventBus;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public DownloadsRecord transition(
            String downloadId,
            DownloadState targetState,
            String historyEventType,
            String errorMessage,
            Map<String, Object> extraDetails
    ) {
        DownloadsRecord rec = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.ID.eq(downloadId))
                .fetchOne();
        if (rec == null) {
            throw new IllegalArgumentException("Download not found: " + downloadId);
        }
        DownloadState current = DownloadState.parse(rec.getState());
        if (!current.canTransitionTo(targetState)) {
            throw new IllegalStateException("Illegal download FSM transition: " + current + " -> " + targetState);
        }

        String now = Instant.now().toString();
        var update = writeDsl.update(Downloads.DOWNLOADS)
                .set(Downloads.DOWNLOADS.STATE, targetState.name())
                .set(Downloads.DOWNLOADS.UPDATED_AT, now);

        if (errorMessage != null) {
            update = update.set(Downloads.DOWNLOADS.ERROR_MESSAGE, errorMessage);
        } else if (targetState == DownloadState.IMPORTED || targetState == DownloadState.COMPLETED || targetState == DownloadState.DOWNLOADING) {
            update = update.set(Downloads.DOWNLOADS.ERROR_MESSAGE, (String) null);
        }
        if (targetState == DownloadState.COMPLETED && rec.getCompletedAt() == null) {
            update = update.set(Downloads.DOWNLOADS.COMPLETED_AT, now)
                    .set(Downloads.DOWNLOADS.PROGRESS_PERCENT, 100.0);
        }
        if (targetState == DownloadState.IMPORTED) {
            update = update.set(Downloads.DOWNLOADS.IMPORTED_AT, now);
        }

        update.where(Downloads.DOWNLOADS.ID.eq(downloadId)).execute();

        if (historyEventType != null && !historyEventType.isBlank()) {
            recordHistory(rec.getWorkId(), downloadId, historyEventType, rec.getMediaSlot(), rec.getReleaseTitle(), extraDetails);
        }

        DownloadsRecord updated = writeDsl.selectFrom(Downloads.DOWNLOADS)
                .where(Downloads.DOWNLOADS.ID.eq(downloadId))
                .fetchOne();
        broadcastUpdate(updated);
        return updated;
    }

    @Transactional
    public void recordHistory(
            String workId,
            String downloadId,
            String eventType,
            String mediaSlot,
            String releaseTitle,
            Map<String, Object> details
    ) {
        writeDsl.insertInto(AcquisitionHistory.ACQUISITION_HISTORY)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.WORK_ID, workId)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.DOWNLOAD_ID, downloadId)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.EVENT_TYPE, eventType)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.MEDIA_SLOT, mediaSlot)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.RELEASE_TITLE, releaseTitle)
                .set(AcquisitionHistory.ACQUISITION_HISTORY.DETAILS_JSON, writeJson(details))
                .set(AcquisitionHistory.ACQUISITION_HISTORY.CREATED_AT, Instant.now().toString())
                .execute();
    }

    public void broadcastUpdate(DownloadsRecord rec) {
        if (rec == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", rec.getId());
        payload.put("workId", rec.getWorkId());
        payload.put("mediaSlot", rec.getMediaSlot());
        payload.put("releaseTitle", rec.getReleaseTitle());
        payload.put("state", rec.getState());
        payload.put("progressPercent", rec.getProgressPercent() == null ? 0.0 : rec.getProgressPercent());
        payload.put("errorMessage", rec.getErrorMessage() == null ? "" : rec.getErrorMessage());
        payload.put("updatedAt", rec.getUpdatedAt());
        eventBus.sendToPermission(Permission.CAN_MANAGE_ACQUISITION, "DOWNLOAD_UPDATED", payload);
    }

    private String writeJson(Map<String, Object> details) {
        try {
            return objectMapper.writeValueAsString(details == null ? Map.of() : details);
        } catch (Exception e) {
            return "{}";
        }
    }
}
