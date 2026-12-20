package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.duplicates.DuplicateDetectionService;
import eu.pajonti.yolk.jooq.tables.ConversionJobs;
import eu.pajonti.yolk.jooq.tables.DropFiles;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.PlaybackSessions;
import eu.pajonti.yolk.jooq.tables.Users;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Domain Micrometer / Prometheus Metrics Binder (REQ-15-03):
 * Exposes live Yolk business gauges on /actuator/prometheus ready for Grafana.
 */
@Component
public class YolkMetricsBinder implements MeterBinder {

    private final DSLContext readDsl;
    private final RealtimeEventBus eventBus;
    private final DuplicateDetectionService duplicateDetection;

    public YolkMetricsBinder(
            @Qualifier("readDsl") DSLContext readDsl,
            RealtimeEventBus eventBus,
            DuplicateDetectionService duplicateDetection
    ) {
        this.readDsl = readDsl;
        this.eventBus = eventBus;
        this.duplicateDetection = duplicateDetection;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("yolk_works_total", this, YolkMetricsBinder::countWorks)
                .description("Total active works in Yolk catalog")
                .register(registry);

        Gauge.builder("yolk_media_files_bytes_total", this, YolkMetricsBinder::sumMediaBytes)
                .description("Total bytes occupied by indexed media files")
                .baseUnit("bytes")
                .register(registry);

        Gauge.builder("yolk_users_total", this, YolkMetricsBinder::countUsers)
                .description("Total user accounts")
                .register(registry);

        Gauge.builder("yolk_active_sessions", this, YolkMetricsBinder::countActiveSessions)
                .description("Active audio playback sessions and WebSocket connections")
                .register(registry);

        Gauge.builder("yolk_duplicates_groups_open", this, YolkMetricsBinder::countDuplicateGroups)
                .description("Open Union-Find duplicate work groups")
                .register(registry);

        Gauge.builder("yolk_drop_pending", this, YolkMetricsBinder::countDropPending)
                .description("Pending files in Yolk Drop review queue")
                .register(registry);

        for (String status : List.of("PENDING", "RUNNING", "COMPLETED", "FAILED", "CANCELLED")) {
            Gauge.builder("yolk_conversion_jobs_total", this, m -> m.countConversionJobs(status))
                    .description("Conversion/polish/fixer pipeline jobs by status")
                    .tag("status", status)
                    .register(registry);
        }
    }

    private double countWorks() {
        return safeLong(readDsl.selectCount().from(Works.WORKS).where(Works.WORKS.DELETED_AT.isNull()).fetchOne(0, Long.class));
    }

    private double sumMediaBytes() {
        return safeLong(readDsl.select(DSL.coalesce(DSL.sum(MediaFiles.MEDIA_FILES.SIZE_BYTES), java.math.BigDecimal.ZERO))
                .from(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .fetchOne(0, Long.class));
    }

    private double countUsers() {
        return safeLong(readDsl.selectCount().from(Users.USERS).fetchOne(0, Long.class));
    }

    private double countActiveSessions() {
        long audioActive = safeLong(readDsl.selectCount().from(PlaybackSessions.PLAYBACK_SESSIONS)
                .where(PlaybackSessions.PLAYBACK_SESSIONS.IS_ACTIVE.eq(1)).fetchOne(0, Long.class));
        return audioActive + eventBus.activeConnectionCount();
    }

    private double countDuplicateGroups() {
        try {
            return duplicateDetection.countOpenGroupsForMetrics();
        } catch (Exception e) {
            return 0.0;
        }
    }

    private double countDropPending() {
        return safeLong(readDsl.selectCount().from(DropFiles.DROP_FILES)
                .where(DropFiles.DROP_FILES.STATUS.eq("PENDING_REVIEW")).fetchOne(0, Long.class));
    }

    private double countConversionJobs(String status) {
        return safeLong(readDsl.selectCount().from(ConversionJobs.CONVERSION_JOBS)
                .where(ConversionJobs.CONVERSION_JOBS.STATUS.eq(status)).fetchOne(0, Long.class));
    }

    private long safeLong(Long v) {
        return v == null ? 0L : v;
    }
}
