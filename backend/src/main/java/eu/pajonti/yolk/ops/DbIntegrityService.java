package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.config.YolkProperties;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

@Service
public class DbIntegrityService {

    public record ForeignKeyViolation(String table, long rowId, String parent, int fkId) {}

    public record DbCheckReport(
            boolean integrityOk,
            List<String> integrityMessages,
            boolean foreignKeysOk,
            List<ForeignKeyViolation> foreignKeyViolations
    ) {}

    private final YolkProperties properties;

    public DbIntegrityService(YolkProperties properties) {
        this.properties = properties;
    }

    public DbCheckReport check() {
        return checkDirect(properties.databasePath());
    }

    public static DbCheckReport checkDirect(Path dbPath) {
        String url = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
        List<String> integrityMsgs = new ArrayList<>();
        List<ForeignKeyViolation> fkViolations = new ArrayList<>();
        boolean integrityOk = false;

        try (Connection conn = DriverManager.getConnection(url); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
                while (rs.next()) {
                    integrityMsgs.add(rs.getString(1));
                }
            }
            integrityOk = integrityMsgs.size() == 1 && "ok".equalsIgnoreCase(integrityMsgs.getFirst());

            try (ResultSet rs = st.executeQuery("PRAGMA foreign_key_check")) {
                while (rs.next()) {
                    fkViolations.add(new ForeignKeyViolation(
                            rs.getString("table"),
                            rs.getLong("rowid"),
                            rs.getString("parent"),
                            rs.getInt("fkid")
                    ));
                }
            }
        } catch (Exception e) {
            integrityMsgs.add("ERROR: " + e.getMessage());
        }
        return new DbCheckReport(integrityOk, integrityMsgs, fkViolations.isEmpty(), fkViolations);
    }

    public static int repairOrphanForeignKeysDirect(Path dbPath, Path backupsDir) {
        DbCheckReport before = checkDirect(dbPath);
        if (before.foreignKeysOk()) {
            return 0;
        }
        BackupService.createBackupDirect(dbPath, backupsDir, "pre_db_repair");
        int removed = 0;
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = OFF");
            for (ForeignKeyViolation v : before.foreignKeyViolations()) {
                if (v.table().matches("^[a-zA-Z0-9_]+$")) {
                    removed += st.executeUpdate("DELETE FROM \"" + v.table() + "\" WHERE rowid = " + v.rowId());
                }
            }
            st.execute("PRAGMA foreign_keys = ON");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to repair SQLite orphan foreign keys: " + e.getMessage(), e);
        }
        return removed;
    }
}
