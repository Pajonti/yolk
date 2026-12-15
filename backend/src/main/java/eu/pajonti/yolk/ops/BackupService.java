package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.config.PendingRestoreInitializer;
import eu.pajonti.yolk.config.YolkProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * WAL-safe online SQLite backup & verified cold restore service (Bindery pattern):
 * - Runs `VACUUM INTO` on a dedicated standalone `mode=ro` connection outside HikariCP pools.
 * - Atomic `.tmp` -> chmod 0600 -> rename.
 * - Cold restore verifies `PRAGMA integrity_check` before staging into `yolk.db.restore-pending`.
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    public record BackupInfo(
            String fileName,
            long sizeBytes,
            String createdAt
    ) {}

    public record RestoreStageResult(
            boolean staged,
            String pendingFile,
            String message
    ) {}

    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;

    public BackupService(YolkProperties properties, SettingsRegistry settingsRegistry) {
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
    }

    public BackupInfo createBackup(String rawLabel) {
        return createBackupDirect(properties.databasePath(), properties.backupsPath(), rawLabel);
    }

    public static BackupInfo createBackupDirect(Path dbPath, Path backupsDir, String rawLabel) {
        try {
            Files.createDirectories(backupsDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create backups directory: " + backupsDir, e);
        }

        String labelSuffix = sanitizeLabel(rawLabel);
        String fileName = "yolk_" + TS_FMT.format(Instant.now()) + (labelSuffix.isEmpty() ? "" : "_" + labelSuffix) + ".db";
        Path tmpTarget = backupsDir.resolve(fileName + ".tmp");
        Path finalTarget = backupsDir.resolve(fileName);

        String escapedTmp = tmpTarget.toAbsolutePath().toString().replace("'", "''");
        String roUrl = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";

        try (Connection conn = DriverManager.getConnection(roUrl); Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout = 10000");
            st.execute("VACUUM INTO '" + escapedTmp + "'");
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tmpTarget);
            } catch (IOException ignored) {
                // ignore
            }
            throw new IllegalStateException("SQLite VACUUM INTO backup failed: " + e.getMessage(), e);
        }

        try {
            PendingRestoreInitializer.setOwnerOnlyPermissions(tmpTarget);
            Files.move(tmpTarget, finalTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            long size = Files.size(finalTarget);
            String createdAt = Files.getLastModifiedTime(finalTarget).toInstant().toString();
            log.info("Created SQLite online backup {} ({} bytes)", finalTarget.getFileName(), size);
            return new BackupInfo(fileName, size, createdAt);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to finalize backup file " + finalTarget, e);
        }
    }

    public List<BackupInfo> listBackups() {
        Path dir = properties.backupsPath();
        if (!Files.exists(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".db"))
                    .sorted(Comparator.comparing((Path p) -> {
                        try {
                            return Files.getLastModifiedTime(p).toInstant();
                        } catch (IOException e) {
                            return Instant.EPOCH;
                        }
                    }).reversed())
                    .map(p -> {
                        try {
                            return new BackupInfo(
                                    p.getFileName().toString(),
                                    Files.size(p),
                                    Files.getLastModifiedTime(p).toInstant().toString()
                            );
                        } catch (IOException e) {
                            return new BackupInfo(p.getFileName().toString(), 0, Instant.EPOCH.toString());
                        }
                    })
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list backups in " + dir, e);
        }
    }

    public Path resolveExistingBackup(String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")
                || !fileName.endsWith(".db")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid backup filename");
        }
        Path candidate = properties.backupsPath().resolve(fileName).normalize();
        if (!candidate.startsWith(properties.backupsPath()) || !Files.exists(candidate)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Backup file not found");
        }
        return candidate;
    }

    public void deleteBackup(String fileName) {
        Path target = resolveExistingBackup(fileName);
        try {
            Files.delete(target);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to delete backup " + fileName, e);
        }
    }

    public BackupInfo uploadBackup(String originalName, InputStream in) {
        try {
            Files.createDirectories(properties.backupsPath());
            String baseLabel = sanitizeLabel(originalName == null ? "uploaded" : originalName.replace(".db", ""));
            String fileName = "yolk_" + TS_FMT.format(Instant.now()) + "_upload_" + (baseLabel.isEmpty() ? "manual" : baseLabel) + ".db";
            Path tmp = properties.backupsPath().resolve(fileName + ".tmp");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            if (!PendingRestoreInitializer.verifySqliteIntegrity(tmp)) {
                Files.deleteIfExists(tmp);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Uploaded file failed SQLite integrity_check");
            }
            Path target = properties.backupsPath().resolve(fileName);
            PendingRestoreInitializer.setOwnerOnlyPermissions(tmp);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return new BackupInfo(fileName, Files.size(target), Files.getLastModifiedTime(target).toInstant().toString());
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to store uploaded backup", e);
        }
    }

    /**
     * Stages a verified backup to `yolk.db.restore-pending` for safe cold swap on next restart.
     */
    public RestoreStageResult stageColdRestore(String fileName) {
        Path source = resolveExistingBackup(fileName);
        if (!PendingRestoreInitializer.verifySqliteIntegrity(source)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Backup file failed PRAGMA integrity_check");
        }
        Path pendingTmp = properties.configPath().resolve("yolk.db.restore-pending.tmp");
        Path pending = properties.configPath().resolve("yolk.db.restore-pending");
        try {
            Files.copy(source, pendingTmp, StandardCopyOption.REPLACE_EXISTING);
            if (!PendingRestoreInitializer.verifySqliteIntegrity(pendingTmp)) {
                Files.deleteIfExists(pendingTmp);
                throw new IllegalStateException("Copied staging file failed secondary integrity_check");
            }
            PendingRestoreInitializer.setOwnerOnlyPermissions(pendingTmp);
            Files.move(pendingTmp, pending, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            log.warn("Staged SQLite cold restore from {} to {}. Restart Yolk to complete restore.", fileName, pending);
            return new RestoreStageResult(true, pending.getFileName().toString(),
                    "Restore verified and staged. Restart Yolk to apply cleanly before WAL pool startup.");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to stage restore file", e);
        }
    }

    public boolean isRestorePending() {
        return Files.exists(properties.configPath().resolve("yolk.db.restore-pending"));
    }

    @Scheduled(cron = "${yolk.backup.cron:0 0 3 * * *}")
    public void runScheduledBackup() {
        if (!settingsRegistry.getBoolean("backup.enabled")) {
            return;
        }
        try {
            createBackup("scheduled");
            pruneOldScheduledBackups(settingsRegistry.getInt("backup.retention_count"));
        } catch (Exception e) {
            log.error("Scheduled SQLite backup failed: {}", e.getMessage());
        }
    }

    public void pruneOldScheduledBackups(int keepCount) {
        int keep = Math.max(1, keepCount);
        List<BackupInfo> scheduled = listBackups().stream()
                .filter(b -> b.fileName().contains("_scheduled"))
                .toList();
        for (int i = keep; i < scheduled.size(); i++) {
            deleteBackup(scheduled.get(i).fileName());
        }
    }

    private static String sanitizeLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        return cleaned.length() <= 40 ? cleaned : cleaned.substring(0, 40);
    }
}
