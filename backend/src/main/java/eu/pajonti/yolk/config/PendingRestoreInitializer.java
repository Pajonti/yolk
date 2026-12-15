package eu.pajonti.yolk.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Runs BEFORE HikariCP opens SQLite connections.
 * 1. Ensures /config and /config/backups directories exist.
 * 2. Applies any staged `.restore-pending` file atomically after verifying PRAGMA integrity_check,
 *    cleaning stale -wal/-shm sidecars to eliminate WAL replay corruption.
 */
public class PendingRestoreInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static final Logger log = LoggerFactory.getLogger(PendingRestoreInitializer.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        Environment env = applicationContext.getEnvironment();
        String configDir = env.getProperty("yolk.config-dir", "./config");
        Path configPath = Path.of(configDir).toAbsolutePath().normalize();
        applyPendingRestore(configPath);
    }

    public static void applyPendingRestore(Path configPath) {
        try {
            Files.createDirectories(configPath);
            Files.createDirectories(configPath.resolve("backups"));
        } catch (IOException e) {
            throw new IllegalStateException("Unable to initialize config directory: " + configPath, e);
        }

        Path dbPath = configPath.resolve("yolk.db");
        Path pendingPath = configPath.resolve("yolk.db.restore-pending");
        if (!Files.exists(pendingPath)) {
            return;
        }

        log.warn("Detected pending SQLite database restore at {}. Verifying integrity before applying...", pendingPath);
        if (!verifySqliteIntegrity(pendingPath)) {
            Path quarantined = configPath.resolve("yolk.db.restore-failed." + TS_FMT.format(Instant.now()));
            try {
                Files.move(pendingPath, quarantined, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // Best effort quarantine
            }
            throw new IllegalStateException("Pending SQLite restore failed PRAGMA integrity_check; quarantined at " + quarantined);
        }

        try {
            if (Files.exists(dbPath)) {
                Path preRestoreBackup = configPath.resolve("backups")
                        .resolve("yolk_pre_restore_" + TS_FMT.format(Instant.now()) + ".db");
                Files.copy(dbPath, preRestoreBackup, StandardCopyOption.REPLACE_EXISTING);
                setOwnerOnlyPermissions(preRestoreBackup);
            }
            // Remove stale WAL/SHM sidecars so old frames are never replayed onto the restored database
            Files.deleteIfExists(Path.of(dbPath + "-wal"));
            Files.deleteIfExists(Path.of(dbPath + "-shm"));
            Files.deleteIfExists(Path.of(dbPath + "-journal"));

            Files.move(pendingPath, dbPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            setOwnerOnlyPermissions(dbPath);
            log.info("SQLite cold restore successfully applied to {}", dbPath);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to swap pending SQLite restore into place", e);
        }
    }

    public static boolean verifySqliteIntegrity(Path sqliteFile) {
        String url = "jdbc:sqlite:file:" + sqliteFile.toAbsolutePath() + "?mode=ro";
        try (Connection conn = DriverManager.getConnection(url);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
            if (!rs.next()) {
                return false;
            }
            String result = rs.getString(1);
            return "ok".equalsIgnoreCase(result);
        } catch (Exception e) {
            log.error("SQLite integrity check failed for {}: {}", sqliteFile, e.getMessage());
            return false;
        }
    }

    public static void setOwnerOnlyPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem
        }
    }
}
