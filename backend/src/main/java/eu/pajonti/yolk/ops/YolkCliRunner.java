package eu.pajonti.yolk.ops;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Embedded standalone CLI subcommands executed without starting the full Spring web server:
 * - `healthcheck`: HTTP liveness probe against 127.0.0.1:$YOLK_PORT$YOLK_BASE_PATH/health/live
 * - `db-check`: PRAGMA integrity_check & foreign_key_check
 * - `db-repair --yes`: pre-repair backup + orphan FK cleanup
 * - `backup [label]`: online VACUUM INTO backup
 */
public final class YolkCliRunner {

    private YolkCliRunner() {}

    public static Integer tryHandleCli(String[] args) {
        if (args == null || args.length == 0) {
            return null;
        }
        String cmd = args[0];
        if (!cmd.equals("healthcheck") && !cmd.equals("db-check") && !cmd.equals("db-repair") && !cmd.equals("backup")) {
            return null;
        }

        Path configDir = Path.of(envOrDefault("YOLK_CONFIG_DIR", "./config")).toAbsolutePath().normalize();
        Path dbPath = configDir.resolve("yolk.db");
        Path backupsDir = configDir.resolve("backups");

        return switch (cmd) {
            case "healthcheck" -> runHealthcheck();
            case "db-check" -> runDbCheck(dbPath);
            case "db-repair" -> runDbRepair(args, dbPath, backupsDir);
            case "backup" -> runBackup(args, dbPath, backupsDir);
            default -> null;
        };
    }

    private static int runHealthcheck() {
        String port = envOrDefault("YOLK_PORT", "8080");
        String base = envOrDefault("YOLK_BASE_PATH", "");
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        URI uri = URI.create("http://127.0.0.1:" + port + base + "/health/live");
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4)).GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return 0;
            }
            System.err.println("Healthcheck failed with status " + resp.statusCode());
            return 1;
        } catch (Exception e) {
            System.err.println("Healthcheck error for " + uri + ": " + e.getMessage());
            return 1;
        }
    }

    private static int runDbCheck(Path dbPath) {
        DbIntegrityService.DbCheckReport report = DbIntegrityService.checkDirect(dbPath);
        System.out.println("Database: " + dbPath);
        System.out.println("Integrity OK: " + report.integrityOk() + " " + report.integrityMessages());
        System.out.println("Foreign keys OK: " + report.foreignKeysOk() + " (violations=" + report.foreignKeyViolations().size() + ")");
        for (var v : report.foreignKeyViolations()) {
            System.out.println("  - table=" + v.table() + " rowid=" + v.rowId() + " parent=" + v.parent());
        }
        return (report.integrityOk() && report.foreignKeysOk()) ? 0 : 1;
    }

    private static int runDbRepair(String[] args, Path dbPath, Path backupsDir) {
        boolean confirmed = args.length >= 2 && "--yes".equals(args[1]);
        if (!confirmed) {
            System.err.println("Refusing to repair without explicit --yes flag");
            return 2;
        }
        int removed = DbIntegrityService.repairOrphanForeignKeysDirect(dbPath, backupsDir);
        System.out.println("Repaired orphan foreign-key rows: " + removed);
        return 0;
    }

    private static int runBackup(String[] args, Path dbPath, Path backupsDir) {
        String label = args.length >= 2 ? args[1] : "cli";
        BackupService.BackupInfo info = BackupService.createBackupDirect(dbPath, backupsDir, label);
        System.out.println("Backup created: " + info.fileName() + " (" + info.sizeBytes() + " bytes)");
        return 0;
    }

    private static String envOrDefault(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }
}
