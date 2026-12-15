package eu.pajonti.yolk.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * Dual-pool SQLite architecture (ADR-05):
 * - writeDataSource: single writer (max=1), WAL, BEGIN IMMEDIATE, foreign_keys=ON, busy_timeout=5000ms.
 * - readDataSource: concurrent readers (max=6), PRAGMA query_only=ON, opened strictly after Flyway migrates.
 */
@Configuration
public class SqliteDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(SqliteDataSourceConfig.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    @Bean(name = "writeDataSource", destroyMethod = "close")
    @Primary
    public HikariDataSource writeDataSource(YolkProperties properties) {
        Path dbPath = properties.databasePath();
        ensureParentDirs(dbPath);

        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqliteConfig.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        sqliteConfig.setBusyTimeout(properties.sqlite().busyTimeoutMs());
        sqliteConfig.enforceForeignKeys(true);
        sqliteConfig.setTempStore(SQLiteConfig.TempStore.MEMORY);
        sqliteConfig.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        sqliteConfig.setCacheSize(-Math.abs(properties.sqlite().cacheSizeKb()));

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("yolk-sqlite-writer");
        hikari.setDriverClassName("org.sqlite.JDBC");
        hikari.setJdbcUrl("jdbc:sqlite:" + dbPath);
        hikari.setMaximumPoolSize(1);
        hikari.setMinimumIdle(1);
        hikari.setAutoCommit(true);
        hikari.setConnectionTimeout(30_000);
        hikari.setDataSourceProperties(sqliteConfig.toProperties());

        HikariDataSource ds = new HikariDataSource(hikari);
        initializeDatabaseWal(ds, dbPath);
        return ds;
    }

    @Bean(name = "flyway")
    public Flyway flyway(@Qualifier("writeDataSource") DataSource writeDataSource, YolkProperties properties) {
        Path dbPath = properties.databasePath();
        Flyway flyway = Flyway.configure()
                .dataSource(writeDataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(false)
                .validateMigrationNaming(true)
                .load();

        if (flyway.info().pending().length > 0 && Files.exists(dbPath) && fileSize(dbPath) > 0) {
            Path preMigrationBackup = properties.backupsPath()
                    .resolve("yolk_pre_migration_" + TS_FMT.format(Instant.now()) + ".db");
            try {
                Files.createDirectories(preMigrationBackup.getParent());
                Files.copy(dbPath, preMigrationBackup, StandardCopyOption.REPLACE_EXISTING);
                PendingRestoreInitializer.setOwnerOnlyPermissions(preMigrationBackup);
                log.info("Created automatic pre-migration SQLite backup at {}", preMigrationBackup);
            } catch (IOException e) {
                log.warn("Could not create pre-migration backup at {}: {}", preMigrationBackup, e.getMessage());
            }
        }

        flyway.migrate();
        return flyway;
    }

    @Bean(name = "readDataSource", destroyMethod = "close")
    @DependsOn("flyway")
    public HikariDataSource readDataSource(YolkProperties properties) {
        Path dbPath = properties.databasePath();
        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.setBusyTimeout(properties.sqlite().busyTimeoutMs());
        sqliteConfig.enforceForeignKeys(true);
        sqliteConfig.setTempStore(SQLiteConfig.TempStore.MEMORY);
        sqliteConfig.setReadOnly(true);
        sqliteConfig.setCacheSize(-Math.abs(properties.sqlite().cacheSizeKb()));

        Properties dsProps = sqliteConfig.toProperties();
        dsProps.setProperty("open_mode", String.valueOf(SQLiteOpenMode.READONLY.flag));

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("yolk-sqlite-reader");
        hikari.setDriverClassName("org.sqlite.JDBC");
        hikari.setJdbcUrl("jdbc:sqlite:" + dbPath);
        hikari.setMaximumPoolSize(Math.max(2, properties.sqlite().readPoolSize()));
        hikari.setMinimumIdle(1);
        hikari.setReadOnly(true);
        hikari.setAutoCommit(true);
        hikari.setConnectionInitSql("PRAGMA query_only = ON; PRAGMA mmap_size = " + properties.sqlite().mmapSizeBytes() + ";");
        hikari.setDataSourceProperties(dsProps);

        return new HikariDataSource(hikari);
    }

    @Bean(name = "writeTransactionManager")
    @Primary
    public PlatformTransactionManager writeTransactionManager(@Qualifier("writeDataSource") DataSource writeDataSource) {
        return new DataSourceTransactionManager(writeDataSource);
    }

    @Bean(name = "writeDsl")
    @Primary
    @DependsOn("flyway")
    public DSLContext writeDsl(@Qualifier("writeDataSource") DataSource writeDataSource) {
        DefaultConfiguration cfg = new DefaultConfiguration();
        cfg.set(SQLDialect.SQLITE);
        cfg.set(new DataSourceConnectionProvider(new TransactionAwareDataSourceProxy(writeDataSource)));
        cfg.set(new Settings().withExecuteLogging(false));
        return DSL.using(cfg);
    }

    @Bean(name = "readDsl")
    @DependsOn("flyway")
    public DSLContext readDsl(@Qualifier("readDataSource") DataSource readDataSource) {
        DefaultConfiguration cfg = new DefaultConfiguration();
        cfg.set(SQLDialect.SQLITE);
        cfg.set(new DataSourceConnectionProvider(readDataSource));
        cfg.set(new Settings().withExecuteLogging(false));
        return DSL.using(cfg);
    }

    private void initializeDatabaseWal(HikariDataSource ds, Path dbPath) {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode = WAL");
            PendingRestoreInitializer.setOwnerOnlyPermissions(dbPath);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize SQLite WAL mode on " + dbPath, e);
        }
    }

    private void ensureParentDirs(Path dbPath) {
        try {
            if (dbPath.getParent() != null) {
                Files.createDirectories(dbPath.getParent());
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to create database directory for " + dbPath, e);
        }
    }

    private long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }
}
