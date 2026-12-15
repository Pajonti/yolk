package eu.pajonti.yolk.config;

import eu.pajonti.yolk.jooq.tables.AuditLogs;
import eu.pajonti.yolk.jooq.tables.Settings;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class SqliteDoublePoolIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempDir.toString());
    }

    @Autowired
    @Qualifier("writeDsl")
    DSLContext writeDsl;

    @Autowired
    @Qualifier("readDsl")
    DSLContext readDsl;

    @Test
    void walModeForeignKeysAndReadOnlyPoolAreEnforced() {
        String journalMode = writeDsl.fetchSingle("PRAGMA journal_mode").get(0, String.class);
        Integer foreignKeys = writeDsl.fetchSingle("PRAGMA foreign_keys").get(0, Integer.class);
        Integer queryOnly = readDsl.fetchSingle("PRAGMA query_only").get(0, Integer.class);

        assertThat(journalMode).isEqualToIgnoringCase("wal");
        assertThat(foreignKeys).isEqualTo(1);
        assertThat(queryOnly).isEqualTo(1);

        // readDsl MUST refuse writes
        assertThatThrownBy(() -> readDsl.insertInto(Settings.SETTINGS)
                .set(Settings.SETTINGS.KEY, "should_fail")
                .set(Settings.SETTINGS.VALUE, "nope")
                .set(Settings.SETTINGS.IS_SECRET, 0)
                .set(Settings.SETTINGS.UPDATED_AT, Instant.now().toString())
                .execute())
                .isInstanceOf(Exception.class);
    }

    @Test
    void concurrentWritesAndReadsSucceedWithoutSqliteBusy() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int idx = i;
                tasks.add(() -> {
                    writeDsl.insertInto(Settings.SETTINGS)
                            .set(Settings.SETTINGS.KEY, "conc.key." + idx)
                            .set(Settings.SETTINGS.VALUE, "val-" + idx)
                            .set(Settings.SETTINGS.IS_SECRET, 0)
                            .set(Settings.SETTINGS.UPDATED_AT, Instant.now().toString())
                            .onConflict(Settings.SETTINGS.KEY)
                            .doUpdate()
                            .set(Settings.SETTINGS.VALUE, "val-" + idx)
                            .execute();
                    return null;
                });
                tasks.add(() -> {
                    readDsl.selectCount().from(Settings.SETTINGS).fetchOne(0, Integer.class);
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        }
        int count = readDsl.selectCount().from(Settings.SETTINGS)
                .where(Settings.SETTINGS.KEY.like("conc.key.%"))
                .fetchOne(0, Integer.class);
        assertThat(count).isEqualTo(20);
    }

    @Test
    void fts5DiacriticFoldingMatchesUnaccentedQuery() {
        writeDsl.insertInto(AuditLogs.AUDIT_LOGS)
                .set(AuditLogs.AUDIT_LOGS.TIMESTAMP, Instant.now().toString())
                .set(AuditLogs.AUDIT_LOGS.ACTION, "TEST_FTS")
                .set(AuditLogs.AUDIT_LOGS.SEVERITY, "INFO")
                .set(AuditLogs.AUDIT_LOGS.ACTOR_USERNAME, "Éléonore")
                .set(AuditLogs.AUDIT_LOGS.DETAILS_JSON, "{\"book\":\"Les Misérables\"}")
                .execute();

        Integer hits = readDsl.fetchSingle(
                "SELECT count(*) FROM audit_logs_fts WHERE audit_logs_fts MATCH ?",
                "miserables"
        ).get(0, Integer.class);
        assertThat(hits).isGreaterThanOrEqualTo(1);
    }

    @Test
    void pendingRestoreInitializerSwapsValidDbAndRejectsCorruptFile(@TempDir Path restoreDir) throws Exception {
        Path original = restoreDir.resolve("yolk.db");
        Path pending = restoreDir.resolve("yolk.db.restore-pending");

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + original); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (v TEXT)");
            s.execute("INSERT INTO t VALUES ('old')");
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + pending); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (v TEXT)");
            s.execute("INSERT INTO t VALUES ('restored')");
        }
        Files.writeString(Path.of(original + "-wal"), "stale wal bytes");

        PendingRestoreInitializer.applyPendingRestore(restoreDir);

        assertThat(Files.exists(pending)).isFalse();
        assertThat(Files.exists(Path.of(original + "-wal"))).isFalse();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + original);
             Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT v FROM t")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("restored");
        }

        // Corrupt restore-pending MUST fail and be quarantined
        Files.writeString(pending, "not a sqlite file at all!");
        assertThatThrownBy(() -> PendingRestoreInitializer.applyPendingRestore(restoreDir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("integrity_check");
        assertThat(Files.exists(pending)).isFalse();
    }
}
