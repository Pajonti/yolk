package eu.pajonti.yolk.ops;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.SystemLogs;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.jooq.DSLContext;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dual-pipeline log viewer (Bindery + Audiobookshelf pattern):
 * - In-memory ring buffer (1000 entries) for instant UI display
 * - Async SQLite persistence (WARN/ERROR) with retention trimming
 * - Realtime WebSocket streaming to admins
 * - Hot runtime log level toggle (TRACE/DEBUG/INFO/WARN/ERROR) without restarting
 */
@Service
public class LogBufferService {

    private static final String APP_LOGGER = "eu.pajonti.yolk";
    private static final Set<String> VALID_LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");

    public record LogEntry(
            String timestamp,
            String level,
            String logger,
            String threadName,
            String message,
            String exception
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final RealtimeEventBus realtimeEventBus;
    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;

    private final Deque<LogEntry> ringBuffer = new ArrayDeque<>();
    private final ExecutorService dbWriter = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("yolk-log-db").factory());
    private AppenderBase<ILoggingEvent> appender;

    public LogBufferService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            RealtimeEventBus realtimeEventBus,
            YolkProperties properties,
            SettingsRegistry settingsRegistry
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.realtimeEventBus = realtimeEventBus;
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
    }

    @PostConstruct
    void attachLogbackAppender() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
            return;
        }
        int capacity = Math.max(100, properties.logs().ringBufferSize());
        appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                String msg = crypto.redactText(event.getFormattedMessage());
                String ex = event.getThrowableProxy() != null
                        ? crypto.redactText(ThrowableProxyUtil.asString(event.getThrowableProxy()))
                        : null;
                LogEntry entry = new LogEntry(
                        Instant.ofEpochMilli(event.getTimeStamp()).toString(),
                        event.getLevel().toString(),
                        event.getLoggerName(),
                        event.getThreadName(),
                        msg,
                        ex
                );
                synchronized (ringBuffer) {
                    if (ringBuffer.size() >= capacity) {
                        ringBuffer.removeFirst();
                    }
                    ringBuffer.addLast(entry);
                }
                realtimeEventBus.sendToAdmins("LOG_LINE", entry);
                if (event.getLevel().isGreaterOrEqual(Level.WARN)) {
                    persistAsync(entry);
                }
            }
        };
        appender.setName("YOLK_RING_BUFFER");
        appender.setContext(context);
        appender.start();
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender);
    }

    @PreDestroy
    void detachAppender() {
        if (appender != null && LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).detachAppender(appender);
            appender.stop();
        }
        dbWriter.shutdown();
    }

    public List<LogEntry> recentLogs(String minLevel, String query, int limit) {
        int safeLimit = Math.max(1, Math.min(1000, limit));
        Level threshold = Level.toLevel(minLevel, Level.TRACE);
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<LogEntry> snapshot;
        synchronized (ringBuffer) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        List<LogEntry> filtered = new ArrayList<>();
        for (int i = snapshot.size() - 1; i >= 0 && filtered.size() < safeLimit; i--) {
            LogEntry e = snapshot.get(i);
            if (!Level.toLevel(e.level(), Level.INFO).isGreaterOrEqual(threshold)) {
                continue;
            }
            if (!needle.isEmpty()
                    && !e.message().toLowerCase(Locale.ROOT).contains(needle)
                    && !e.logger().toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            filtered.add(e);
        }
        return filtered;
    }

    public List<LogEntry> persistedErrorLogs(int limit) {
        int safeLimit = Math.max(1, Math.min(500, limit));
        return readDsl.selectFrom(SystemLogs.SYSTEM_LOGS)
                .orderBy(SystemLogs.SYSTEM_LOGS.ID.desc())
                .limit(safeLimit)
                .fetch(r -> new LogEntry(
                        r.getTimestamp(), r.getLevel(), r.getLogger(), r.getThreadName(), r.getMessage(), r.getException()
                ));
    }

    public String currentAppLogLevel() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            Level level = context.getLogger(APP_LOGGER).getEffectiveLevel();
            return level.toString();
        }
        return "INFO";
    }

    public String setAppLogLevel(String rawLevel) {
        String normalized = rawLevel == null ? "" : rawLevel.trim().toUpperCase(Locale.ROOT);
        if (!VALID_LEVELS.contains(normalized)) {
            throw new IllegalArgumentException("Log level must be one of " + VALID_LEVELS);
        }
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(APP_LOGGER).setLevel(Level.valueOf(normalized));
        }
        return currentAppLogLevel();
    }

    @Scheduled(cron = "0 15 2 * * *")
    public void trimOldPersistedLogs() {
        int days = Math.max(1, settingsRegistry.getInt("logs.retention_days"));
        String cutoff = Instant.now().minus(days, ChronoUnit.DAYS).toString();
        writeDsl.deleteFrom(SystemLogs.SYSTEM_LOGS)
                .where(SystemLogs.SYSTEM_LOGS.TIMESTAMP.lt(cutoff))
                .execute();
    }

    private void persistAsync(LogEntry entry) {
        if (dbWriter.isShutdown()) {
            return;
        }
        dbWriter.execute(() -> {
            try {
                writeDsl.insertInto(SystemLogs.SYSTEM_LOGS)
                        .set(SystemLogs.SYSTEM_LOGS.TIMESTAMP, entry.timestamp())
                        .set(SystemLogs.SYSTEM_LOGS.LEVEL, entry.level())
                        .set(SystemLogs.SYSTEM_LOGS.LOGGER, entry.logger())
                        .set(SystemLogs.SYSTEM_LOGS.THREAD_NAME, entry.threadName())
                        .set(SystemLogs.SYSTEM_LOGS.MESSAGE, entry.message())
                        .set(SystemLogs.SYSTEM_LOGS.EXCEPTION, entry.exception())
                        .execute();
            } catch (Exception ignored) {
                // Never recursively log DB persistence failures
            }
        });
    }
}
