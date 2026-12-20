-- Yolk Phase 5 Schema: Pipelines (Calibre/Fixer), Duplicates (5-Signal Union-Find), Reversible Migrations, Custom Fields, Reading Goals, Search Telemetry & GeoIP Audit

-- ============================================================================
-- A. Persistent Conversion, Polish, Kindle EPUB Fixer & CBR->CBZ Job Queue
-- ============================================================================

CREATE TABLE conversion_jobs (
    id TEXT PRIMARY KEY,
    batch_id TEXT,
    job_type TEXT NOT NULL,                                 -- CONVERT | POLISH | EPUB_FIXER | CBR_TO_CBZ | EMBED_METADATA
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    media_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    source_format TEXT NOT NULL,
    target_format TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | RUNNING | COMPLETED | FAILED | CANCELLED
    progress_percent INTEGER NOT NULL DEFAULT 0,
    options_json TEXT NOT NULL DEFAULT '{}',
    output_media_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    output_path TEXT,
    backup_path TEXT,
    log_output TEXT,
    error_message TEXT,
    triggered_by_user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    run_after TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_conversion_jobs_due ON conversion_jobs (status, run_after);
CREATE INDEX idx_conversion_jobs_work ON conversion_jobs (work_id, created_at DESC);
CREATE INDEX idx_conversion_jobs_batch ON conversion_jobs (batch_id) WHERE batch_id IS NOT NULL;

-- ============================================================================
-- B. 5-Signal Union-Find Duplicate Index, Dismissals & Resolution History
-- ============================================================================

CREATE TABLE duplicate_book_keys (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    signal_type TEXT NOT NULL,                              -- ISBN | EXTERNAL_ID | TITLE_AUTHOR | SAME_FOLDER | FILENAME
    signal_key TEXT NOT NULL,
    confidence REAL NOT NULL DEFAULT 1.0,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_dup_keys_work_sig ON duplicate_book_keys (work_id, signal_type, signal_key);
CREATE INDEX idx_dup_keys_lookup ON duplicate_book_keys (signal_type, signal_key);

CREATE TABLE duplicate_dismissals (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    pair_key TEXT NOT NULL,
    work_id_a TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    work_id_b TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    reason TEXT,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_dup_dismissals_user_pair ON duplicate_dismissals (user_id, pair_key);

CREATE TABLE duplicate_resolutions (
    id TEXT PRIMARY KEY,
    strategy TEXT NOT NULL,                                 -- newest | oldest | merge | highest_quality_format | most_metadata | largest_file_size
    survivor_work_id TEXT REFERENCES works (id) ON DELETE SET NULL,
    removed_work_ids_json TEXT NOT NULL DEFAULT '[]',
    backup_dir TEXT,
    bytes_freed INTEGER NOT NULL DEFAULT 0,
    summary_json TEXT NOT NULL DEFAULT '{}',
    resolved_by_user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_dup_resolutions_time ON duplicate_resolutions (created_at DESC);

-- ============================================================================
-- C. Migration Runs & Granular Provenance Log (Full Preview & Rollback)
-- ============================================================================

CREATE TABLE migration_runs (
    id TEXT PRIMARY KEY,
    source_type TEXT NOT NULL,                              -- CALIBRE_DB | AUDIOBOOKSHELF_API | READARR_DB | GRIMMORY_JSON | GOODREADS_CSV | AUTHORS_CSV
    status TEXT NOT NULL DEFAULT 'PREVIEW',                 -- PREVIEW | RUNNING | COMPLETED | FAILED | ROLLED_BACK
    target_library_id TEXT REFERENCES libraries (id) ON DELETE SET NULL,
    source_label TEXT,
    options_json TEXT NOT NULL DEFAULT '{}',
    preview_json TEXT NOT NULL DEFAULT '{}',
    stats_json TEXT NOT NULL DEFAULT '{}',
    error_message TEXT,
    triggered_by_user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    started_at TEXT,
    finished_at TEXT,
    rolled_back_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_migration_runs_time ON migration_runs (created_at DESC);

CREATE TABLE migration_provenance (
    id TEXT PRIMARY KEY,
    migration_run_id TEXT NOT NULL REFERENCES migration_runs (id) ON DELETE CASCADE,
    seq_order INTEGER NOT NULL,
    entity_type TEXT NOT NULL,                              -- WORK | MEDIA_FILE | CONTRIBUTOR | SERIES | TAXONOMY | SHELF | SHELF_ITEM | PROGRESS | CUSTOM_FIELD_DEF | CUSTOM_FIELD_VALUE | INDEXER | DOWNLOAD_CLIENT | BLOCKLIST | UNMATCHED_UNIT
    entity_id TEXT NOT NULL,
    action TEXT NOT NULL,                                   -- CREATED | UPDATED
    snapshot_before_json TEXT,
    rolled_back INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_migration_prov_run_seq ON migration_provenance (migration_run_id, seq_order DESC);

-- ============================================================================
-- D. Annual Reading Goals & Search Analytics Telemetry
-- ============================================================================

CREATE TABLE reading_goals (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    year INTEGER NOT NULL,
    target_books INTEGER NOT NULL DEFAULT 0,
    target_hours REAL NOT NULL DEFAULT 0.0,
    target_pages INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_reading_goals_user_year ON reading_goals (user_id, year);

CREATE TABLE search_events (
    id TEXT PRIMARY KEY,
    user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    query_text TEXT NOT NULL,
    result_count INTEGER NOT NULL DEFAULT 0,
    channel TEXT NOT NULL DEFAULT 'WEB',                    -- WEB | OPDS | KOMGA | ABS
    created_at TEXT NOT NULL
);

CREATE INDEX idx_search_events_time ON search_events (created_at DESC);

-- ============================================================================
-- E. Typed Custom Fields (Catalog, Magic Shelves & Content Restrictions)
-- ============================================================================

CREATE TABLE custom_field_defs (
    id TEXT PRIMARY KEY,
    slug TEXT NOT NULL UNIQUE,
    label TEXT NOT NULL,
    field_type TEXT NOT NULL,                               -- TEXT | INT | FLOAT | BOOL | RATING | ENUM | DATE | MULTI_TEXT
    description TEXT,
    enum_options_json TEXT NOT NULL DEFAULT '[]',
    default_value TEXT,
    show_on_card INTEGER NOT NULL DEFAULT 0,
    display_order INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE work_custom_values (
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    field_id TEXT NOT NULL REFERENCES custom_field_defs (id) ON DELETE CASCADE,
    value_text TEXT,
    value_num REAL,
    value_bool INTEGER,
    value_json TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (work_id, field_id)
);

CREATE INDEX idx_work_custom_values_field_text ON work_custom_values (field_id, value_text);
CREATE INDEX idx_work_custom_values_field_num ON work_custom_values (field_id, value_num);

-- ============================================================================
-- F. Opt-In GeoIP Columns on Audit Logs
-- ============================================================================

ALTER TABLE audit_logs ADD COLUMN country_code TEXT;
ALTER TABLE audit_logs ADD COLUMN country_name TEXT;
