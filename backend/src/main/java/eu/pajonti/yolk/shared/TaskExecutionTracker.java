package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.jooq.tables.TaskHistory;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persistent task tracker with SkipIfStillRunning guard, hot cancellation and realtime WebSocket progress (REQ-14-01).
 */
@Service
public class TaskExecutionTracker {

    private static final Logger log = LoggerFactory.getLogger(TaskExecutionTracker.class);

    public record TaskView(
            String id,
            String taskType,
            String status,
            int progressPercent,
            String message,
            String errorDetails,
            String triggeredBy,
            String startedAt,
            String finishedAt
    ) {}

    public static final class RunningTaskHandle {
        private final String id;
        private final String taskType;
        private final String lockKey;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final TaskExecutionTracker owner;

        RunningTaskHandle(String id, String taskType, String lockKey, TaskExecutionTracker owner) {
            this.id = id;
            this.taskType = taskType;
            this.lockKey = lockKey;
            this.owner = owner;
        }

        public String id() {
            return id;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void requestCancel() {
            cancelled.set(true);
        }

        public void progress(int percent, String message) {
            owner.updateProgress(id, taskType, Math.clamp(percent, 0, 100), message);
        }

        public void complete(String message) {
            owner.finish(id, taskType, lockKey, cancelled.get() ? "CANCELLED" : "COMPLETED", 100, message, null);
        }

        public void fail(Throwable error) {
            String msg = error != null && error.getMessage() != null ? error.getMessage() : "Task failed";
            owner.finish(id, taskType, lockKey, "FAILED", 0, msg, msg);
        }
    }

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final RealtimeEventBus realtimeEventBus;
    private final ConcurrentHashMap<String, RunningTaskHandle> activeByLockKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RunningTaskHandle> activeById = new ConcurrentHashMap<>();

    public TaskExecutionTracker(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            RealtimeEventBus realtimeEventBus
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.realtimeEventBus = realtimeEventBus;
    }

    public Optional<RunningTaskHandle> tryStart(String taskType, String lockKey, String triggeredBy, String initialMessage) {
        String id = UUID.randomUUID().toString();
        RunningTaskHandle handle = new RunningTaskHandle(id, taskType, lockKey, this);
        if (activeByLockKey.putIfAbsent(lockKey, handle) != null) {
            log.info("Skipping task {} (lockKey={}): already running", taskType, lockKey);
            return Optional.empty();
        }
        activeById.put(id, handle);

        String now = Instant.now().toString();
        writeDsl.insertInto(TaskHistory.TASK_HISTORY)
                .set(TaskHistory.TASK_HISTORY.ID, id)
                .set(TaskHistory.TASK_HISTORY.TASK_TYPE, taskType)
                .set(TaskHistory.TASK_HISTORY.STATUS, "RUNNING")
                .set(TaskHistory.TASK_HISTORY.PROGRESS_PERCENT, 0)
                .set(TaskHistory.TASK_HISTORY.MESSAGE, initialMessage)
                .set(TaskHistory.TASK_HISTORY.TRIGGERED_BY, triggeredBy)
                .set(TaskHistory.TASK_HISTORY.STARTED_AT, now)
                .execute();

        broadcast(id, taskType, "RUNNING", 0, initialMessage);
        return Optional.of(handle);
    }

    public boolean cancel(String taskId) {
        RunningTaskHandle handle = activeById.get(taskId);
        if (handle == null) {
            return false;
        }
        handle.requestCancel();
        broadcast(taskId, handle.taskType, "CANCELLING", -1, "Cancellation requested");
        return true;
    }

    public List<TaskView> recentTasks(int limit) {
        int clamped = Math.clamp(limit, 1, 200);
        return readDsl.selectFrom(TaskHistory.TASK_HISTORY)
                .orderBy(TaskHistory.TASK_HISTORY.STARTED_AT.desc())
                .limit(clamped)
                .fetch(r -> new TaskView(
                        r.getId(),
                        r.getTaskType(),
                        r.getStatus(),
                        r.getProgressPercent(),
                        r.getMessage(),
                        r.getErrorDetails(),
                        r.getTriggeredBy(),
                        r.getStartedAt(),
                        r.getFinishedAt()
                ));
    }

    private void updateProgress(String id, String taskType, int percent, String message) {
        writeDsl.update(TaskHistory.TASK_HISTORY)
                .set(TaskHistory.TASK_HISTORY.PROGRESS_PERCENT, percent)
                .set(TaskHistory.TASK_HISTORY.MESSAGE, message)
                .where(TaskHistory.TASK_HISTORY.ID.eq(id))
                .execute();
        broadcast(id, taskType, "RUNNING", percent, message);
    }

    private void finish(String id, String taskType, String lockKey, String status, int percent, String message, String error) {
        activeByLockKey.remove(lockKey);
        activeById.remove(id);
        writeDsl.update(TaskHistory.TASK_HISTORY)
                .set(TaskHistory.TASK_HISTORY.STATUS, status)
                .set(TaskHistory.TASK_HISTORY.PROGRESS_PERCENT, percent)
                .set(TaskHistory.TASK_HISTORY.MESSAGE, message)
                .set(TaskHistory.TASK_HISTORY.ERROR_DETAILS, error)
                .set(TaskHistory.TASK_HISTORY.FINISHED_AT, Instant.now().toString())
                .where(TaskHistory.TASK_HISTORY.ID.eq(id))
                .execute();
        broadcast(id, taskType, status, percent, message);
    }

    private void broadcast(String id, String taskType, String status, int percent, String message) {
        realtimeEventBus.sendToAdmins("TASK_PROGRESS", Map.of(
                "taskId", id,
                "taskType", taskType,
                "status", status,
                "progressPercent", percent,
                "message", message == null ? "" : message
        ));
    }
}
