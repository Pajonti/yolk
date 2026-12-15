-- Yolk Phase 2 Schema: Acquisition *arr (Bindery), Monitoring, Indexers, Download Clients,
-- 11-State FSM, Blocklist, User Requests & Persistent Notifications Outbox

-- ============================================================================
-- A. Extend Contributors with Fine-Grained Acquisition Monitoring Fields
-- ============================================================================

ALTER TABLE contributors ADD COLUMN monitor_latest_count INTEGER NOT NULL DEFAULT 5;
ALTER TABLE contributors ADD COLUMN monitor_new_items TEXT NOT NULL DEFAULT 'ALL';
ALTER TABLE contributors ADD COLUMN preferred_media_mode TEXT NOT NULL DEFAULT 'EBOOK';
ALTER TABLE contributors ADD COLUMN root_folder_id TEXT;
ALTER TABLE contributors ADD COLUMN quality_profile_id TEXT;
ALTER TABLE contributors ADD COLUMN metadata_profile_id TEXT;
ALTER TABLE contributors ADD COLUMN preferred_narrators_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE contributors ADD COLUMN edition_preference TEXT NOT NULL DEFAULT 'PREFER_UNABRIDGED';

-- ============================================================================
-- B. Quality, Metadata & Delay Profiles (Seeded with Sane Defaults)
-- ============================================================================

CREATE TABLE quality_profiles (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    media_type TEXT NOT NULL DEFAULT 'EBOOK',               -- EBOOK | AUDIOBOOK | COMIC
    formats_json TEXT NOT NULL DEFAULT '[]',                -- Ordered preferred formats ["EPUB","KEPUB","AZW3","MOBI","PDF"]
    min_size_mb REAL NOT NULL DEFAULT 0.0,
    max_size_mb REAL NOT NULL DEFAULT 0.0,                  -- 0 = unlimited
    upgrade_allowed INTEGER NOT NULL DEFAULT 1,
    cutoff_format TEXT,
    remove_replaced INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE metadata_profiles (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    allowed_languages_json TEXT NOT NULL DEFAULT '["fr","en"]',
    min_popularity REAL NOT NULL DEFAULT 0.0,
    skip_missing_date INTEGER NOT NULL DEFAULT 0,
    skip_missing_isbn INTEGER NOT NULL DEFAULT 0,
    skip_parts_and_sets INTEGER NOT NULL DEFAULT 1,
    skip_series_secondary INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE delay_profiles (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    preferred_protocol TEXT NOT NULL DEFAULT 'USENET',      -- USENET | TORRENT
    usenet_delay_minutes INTEGER NOT NULL DEFAULT 0,
    torrent_delay_minutes INTEGER NOT NULL DEFAULT 60,
    bypass_if_highest_quality INTEGER NOT NULL DEFAULT 1,
    is_default INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

-- ============================================================================
-- C. Indexers (Newznab / Torznab) & Prowlarr Sync
-- ============================================================================

CREATE TABLE prowlarr_instances (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    base_url TEXT NOT NULL,
    api_key_enc TEXT NOT NULL,
    sync_enabled INTEGER NOT NULL DEFAULT 1,
    sync_categories_json TEXT NOT NULL DEFAULT '[7000,7020,3030,7030]',
    last_synced_at TEXT,
    last_error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE download_clients (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    client_type TEXT NOT NULL,                              -- SABNZBD | NZBGET | QBITTORRENT | TRANSMISSION | DELUGE | RTORRENT | SLSKD
    protocol TEXT NOT NULL,                                 -- USENET | TORRENT | SOULSEEK
    host TEXT NOT NULL,
    port INTEGER NOT NULL,
    use_ssl INTEGER NOT NULL DEFAULT 0,
    url_base TEXT NOT NULL DEFAULT '',
    username TEXT,
    password_enc TEXT,
    api_key_enc TEXT,
    ebook_category TEXT NOT NULL DEFAULT 'yolk-ebooks',
    audiobook_category TEXT NOT NULL DEFAULT 'yolk-audiobooks',
    comic_category TEXT NOT NULL DEFAULT 'yolk-comics',
    enable_ebook INTEGER NOT NULL DEFAULT 1,
    enable_audiobook INTEGER NOT NULL DEFAULT 1,
    enable_comic INTEGER NOT NULL DEFAULT 1,
    remove_on_import INTEGER NOT NULL DEFAULT 0,
    priority INTEGER NOT NULL DEFAULT 50,
    path_remap_json TEXT NOT NULL DEFAULT '[]',             -- [{"remotePrefix":"/downloads","localPrefix":"/downloads"}]
    enabled INTEGER NOT NULL DEFAULT 1,
    last_health_status TEXT NOT NULL DEFAULT 'UNKNOWN',
    last_health_checked_at TEXT,
    last_error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE indexers (
    id TEXT PRIMARY KEY,
    prowlarr_instance_id TEXT REFERENCES prowlarr_instances (id) ON DELETE SET NULL,
    prowlarr_indexer_id INTEGER,
    name TEXT NOT NULL,
    protocol TEXT NOT NULL,                                 -- NEWZNAB | TORZNAB
    base_url TEXT NOT NULL,
    api_key_enc TEXT,
    categories_json TEXT NOT NULL DEFAULT '[7020,3030,7030]',
    include_parent_categories INTEGER NOT NULL DEFAULT 1,
    priority INTEGER NOT NULL DEFAULT 25,
    enable_rss INTEGER NOT NULL DEFAULT 1,
    enable_automatic INTEGER NOT NULL DEFAULT 1,
    enable_interactive INTEGER NOT NULL DEFAULT 1,
    freeleech_only INTEGER NOT NULL DEFAULT 0,
    daily_query_limit INTEGER NOT NULL DEFAULT 0,           -- 0 = unlimited (24h rolling window)
    seed_ratio_limit REAL,
    seed_time_minutes INTEGER,
    download_client_id TEXT REFERENCES download_clients (id) ON DELETE SET NULL,
    consecutive_failures INTEGER NOT NULL DEFAULT 0,
    cooldown_until TEXT,
    last_error TEXT,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_indexers_prowlarr ON indexers (prowlarr_instance_id, prowlarr_indexer_id);

CREATE TABLE indexer_query_counts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    indexer_id TEXT NOT NULL REFERENCES indexers (id) ON DELETE CASCADE,
    query_type TEXT NOT NULL DEFAULT 'SEARCH',              -- SEARCH | RSS | CAPS
    queried_at TEXT NOT NULL
);

CREATE INDEX idx_indexer_query_counts_window ON indexer_query_counts (indexer_id, queried_at DESC);

-- ============================================================================
-- D. 11-State Download FSM, Pending Releases, Blocklist & Immutable History
-- ============================================================================

CREATE TABLE downloads (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    edition_id TEXT REFERENCES editions (id) ON DELETE SET NULL,
    media_slot TEXT NOT NULL DEFAULT 'EBOOK',               -- EBOOK | COMIC | AUDIOBOOK
    indexer_id TEXT REFERENCES indexers (id) ON DELETE SET NULL,
    download_client_id TEXT REFERENCES download_clients (id) ON DELETE SET NULL,
    protocol TEXT NOT NULL DEFAULT 'TORRENT',               -- USENET | TORRENT | SOULSEEK
    release_title TEXT NOT NULL,
    release_guid TEXT NOT NULL,
    info_hash TEXT,
    external_id TEXT,
    download_url TEXT,
    size_bytes INTEGER NOT NULL DEFAULT 0,
    quality_format TEXT,
    state TEXT NOT NULL DEFAULT 'GRABBED',                  -- GRABBED | DOWNLOADING | COMPLETED | IMPORT_PENDING | IMPORTING | IMPORTED | FAILED | IMPORT_FAILED | IMPORT_BLOCKED | IMPORT_EXTERNAL | IMPORT_HELD
    progress_percent REAL NOT NULL DEFAULT 0.0,
    download_path TEXT,
    imported_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    is_upgrade INTEGER NOT NULL DEFAULT 0,
    is_slskd INTEGER NOT NULL DEFAULT 0,
    held_payload_json TEXT,
    held_until TEXT,
    stalled_since TEXT,
    error_message TEXT,
    grabbed_at TEXT NOT NULL,
    completed_at TEXT,
    imported_at TEXT,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_downloads_state ON downloads (state, updated_at DESC);
CREATE INDEX idx_downloads_work ON downloads (work_id, media_slot);
CREATE INDEX idx_downloads_external ON downloads (download_client_id, external_id);

CREATE TABLE pending_releases (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    media_slot TEXT NOT NULL DEFAULT 'EBOOK',
    indexer_id TEXT REFERENCES indexers (id) ON DELETE SET NULL,
    reason TEXT NOT NULL,                                   -- DELAY_PROFILE | FREELEECH_WAIT
    release_title TEXT NOT NULL,
    release_guid TEXT NOT NULL,
    protocol TEXT NOT NULL,
    score REAL NOT NULL DEFAULT 0.0,
    release_json TEXT NOT NULL,
    release_after TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_pending_releases_due ON pending_releases (release_after ASC);

CREATE TABLE blocklist (
    id TEXT PRIMARY KEY,
    scope TEXT NOT NULL DEFAULT 'RELEASE',                  -- BOOK | RELEASE
    work_id TEXT REFERENCES works (id) ON DELETE CASCADE,
    release_guid TEXT,
    info_hash TEXT,
    release_title TEXT NOT NULL,
    indexer_id TEXT REFERENCES indexers (id) ON DELETE SET NULL,
    reason TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_blocklist_guid ON blocklist (release_guid);
CREATE INDEX idx_blocklist_hash ON blocklist (info_hash);
CREATE INDEX idx_blocklist_work ON blocklist (work_id);

CREATE TABLE acquisition_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    work_id TEXT REFERENCES works (id) ON DELETE SET NULL,
    download_id TEXT REFERENCES downloads (id) ON DELETE SET NULL,
    event_type TEXT NOT NULL,                               -- GRABBED | IMPORTED | UPGRADED | FAILED | IMPORT_BLOCKED | LANGUAGE_CORRECTED | REJECTED | HELD | RELEASED
    media_slot TEXT,
    release_title TEXT,
    details_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL
);

CREATE INDEX idx_acquisition_history_created ON acquisition_history (created_at DESC);
CREATE INDEX idx_acquisition_history_work ON acquisition_history (work_id, created_at DESC);

-- ============================================================================
-- E. Monitoring, Search Holds, Import Lists & Discover Recommendations
-- ============================================================================

CREATE TABLE series_monitoring (
    series_id TEXT PRIMARY KEY REFERENCES series (id) ON DELETE CASCADE,
    monitored INTEGER NOT NULL DEFAULT 1,
    monitor_mode TEXT NOT NULL DEFAULT 'UPCOMING',          -- UPCOMING | ALL
    preferred_media_mode TEXT NOT NULL DEFAULT 'EBOOK',
    library_id TEXT REFERENCES libraries (id) ON DELETE SET NULL,
    quality_profile_id TEXT REFERENCES quality_profiles (id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE book_search_holds (
    work_id TEXT PRIMARY KEY REFERENCES works (id) ON DELETE CASCADE,
    hold_until TEXT NOT NULL,
    reason TEXT NOT NULL DEFAULT 'FUTURE_RELEASE',
    created_at TEXT NOT NULL
);

CREATE INDEX idx_book_search_holds_until ON book_search_holds (hold_until);

CREATE TABLE import_lists (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    provider TEXT NOT NULL DEFAULT 'HARDCOVER_LIST',        -- HARDCOVER_LIST | CUSTOM_URL
    source_ref TEXT NOT NULL,
    api_token_enc TEXT,
    target_library_id TEXT REFERENCES libraries (id) ON DELETE SET NULL,
    media_mode TEXT NOT NULL DEFAULT 'EBOOK',
    sync_interval_hours INTEGER NOT NULL DEFAULT 24,
    auto_monitor INTEGER NOT NULL DEFAULT 1,
    enabled INTEGER NOT NULL DEFAULT 1,
    last_synced_at TEXT,
    last_error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE import_list_exclusions (
    id TEXT PRIMARY KEY,
    provider TEXT NOT NULL,
    foreign_id TEXT NOT NULL,
    title TEXT NOT NULL,
    author_name TEXT,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_import_list_exclusions_unique ON import_list_exclusions (provider, foreign_id);

CREATE TABLE recommendations (
    id TEXT PRIMARY KEY,
    provider TEXT NOT NULL,
    foreign_id TEXT NOT NULL,
    title TEXT NOT NULL,
    author_name TEXT,
    cover_url TEXT,
    published_year INTEGER,
    language TEXT,
    reason TEXT,
    score REAL NOT NULL DEFAULT 0.0,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_recommendations_unique ON recommendations (provider, foreign_id);

CREATE TABLE recommendation_dismissals (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    target_type TEXT NOT NULL,                              -- WORK | AUTHOR
    target_key TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_rec_dismissals_unique ON recommendation_dismissals (user_id, target_type, target_key);

-- ============================================================================
-- F. User Requests Workflow
-- ============================================================================

CREATE TABLE requests (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    requested_for_username TEXT,                            -- Delegated Seerr / external portal user
    kind TEXT NOT NULL DEFAULT 'BOOK',                      -- BOOK | AUTHOR
    foreign_id TEXT,
    provider TEXT,
    title TEXT NOT NULL,
    author_name TEXT,
    cover_url TEXT,
    media_mode TEXT NOT NULL DEFAULT 'EBOOK',               -- EBOOK | AUDIOBOOK | BOTH
    language TEXT NOT NULL DEFAULT 'fr',
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | APPROVED | DECLINED | FULFILLED | FAILED
    auto_approved INTEGER NOT NULL DEFAULT 0,
    reviewer_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    reviewer_note TEXT,
    work_id TEXT REFERENCES works (id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    resolved_at TEXT,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_requests_user_status ON requests (user_id, status, created_at DESC);
CREATE INDEX idx_requests_status_created ON requests (status, created_at DESC);

-- ============================================================================
-- G. Persistent Notifications Outbox & Scheduled Jobs
-- ============================================================================

CREATE TABLE notification_channels (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    channel_type TEXT NOT NULL,                             -- WEBHOOK | NTFY | APPRISE | SMTP
    target_url_enc TEXT NOT NULL,
    auth_secret_enc TEXT,
    headers_json TEXT NOT NULL DEFAULT '{}',
    template_json TEXT NOT NULL DEFAULT '{}',
    events_json TEXT NOT NULL DEFAULT '["GRABBED","BOOK_IMPORTED","BOOK_UPGRADED","DOWNLOAD_FAILED","REQUEST_CREATED","REQUEST_RESOLVED"]',
    enabled INTEGER NOT NULL DEFAULT 1,
    consecutive_failures INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    last_sent_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE notification_deliveries (
    id TEXT PRIMARY KEY,
    channel_id TEXT NOT NULL REFERENCES notification_channels (id) ON DELETE CASCADE,
    event_type TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | SENDING | SENT | FAILED | DEAD
    attempt_count INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    next_attempt_at TEXT NOT NULL,
    http_status INTEGER,
    last_error TEXT,
    created_at TEXT NOT NULL,
    sent_at TEXT
);

CREATE INDEX idx_notification_deliveries_due ON notification_deliveries (status, next_attempt_at ASC);
CREATE INDEX idx_notification_deliveries_channel ON notification_deliveries (channel_id, created_at DESC);

CREATE TABLE scheduled_jobs (
    id TEXT PRIMARY KEY,
    job_type TEXT NOT NULL,
    dedupe_key TEXT NOT NULL UNIQUE,
    payload_json TEXT NOT NULL DEFAULT '{}',
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | RUNNING | COMPLETED | FAILED | CANCELLED
    run_after TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_scheduled_jobs_due ON scheduled_jobs (status, run_after ASC);

-- ============================================================================
-- Seed Default Profiles (Quality, Metadata, Delay)
-- ============================================================================

INSERT INTO quality_profiles (id, name, media_type, formats_json, min_size_mb, max_size_mb, upgrade_allowed, cutoff_format, remove_replaced, is_default, created_at, updated_at) VALUES
('qp-ebook-default', 'Ebook Standard', 'EBOOK', '["EPUB","KEPUB","AZW3","MOBI","FB2","PDF"]', 0.05, 500.0, 1, 'EPUB', 0, 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('qp-audio-default', 'Audiobook Standard', 'AUDIOBOOK', '["M4B","FLAC","OPUS","MP3"]', 5.0, 10240.0, 1, 'M4B', 0, 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('qp-comic-default', 'Comic / Manga Standard', 'COMIC', '["CBZ","CBR","CB7","PDF"]', 1.0, 2048.0, 1, 'CBZ', 0, 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');

INSERT INTO metadata_profiles (id, name, allowed_languages_json, min_popularity, skip_missing_date, skip_missing_isbn, skip_parts_and_sets, skip_series_secondary, is_default, created_at, updated_at) VALUES
('mp-default', 'Profil Métadonnées Standard', '["fr","en"]', 0.0, 0, 0, 1, 0, 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');

INSERT INTO delay_profiles (id, name, preferred_protocol, usenet_delay_minutes, torrent_delay_minutes, bypass_if_highest_quality, is_default, created_at, updated_at) VALUES
('dp-default', 'Usenet prioritaire (60m Torrent)', 'USENET', 0, 60, 1, 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');
