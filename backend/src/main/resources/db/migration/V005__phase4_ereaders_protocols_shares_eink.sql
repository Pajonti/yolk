-- Yolk Phase 4 Schema: Triple Position Bridge, Kobo Sync, KOReader, OPDS, Komga, Send-to-eReader, Open RSS, Public Shares, Hardcover Sync & E-Ink QR Login

-- ============================================================================
-- A. Kobo Sync, KoboSpanMap & 2-Way Shelf Archive Tracking
-- ============================================================================

CREATE TABLE kobo_user_settings (
    user_id TEXT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    token_enc TEXT NOT NULL,
    proxy_enabled INTEGER NOT NULL DEFAULT 0,               -- 0 = 100% offline default, 1 = Kobo Store Proxy
    auto_sync_all_shelves INTEGER NOT NULL DEFAULT 0,
    convert_to_kepub INTEGER NOT NULL DEFAULT 1,
    convert_cbx_to_kepub INTEGER NOT NULL DEFAULT 1,
    cbx_jpeg_quality INTEGER NOT NULL DEFAULT 85,
    progress_min_threshold REAL NOT NULL DEFAULT 1.0,
    progress_finished_threshold REAL NOT NULL DEFAULT 98.5,
    force_full_sync INTEGER NOT NULL DEFAULT 0,
    last_sync_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE kobo_span_maps (
    id TEXT PRIMARY KEY,
    media_file_id TEXT NOT NULL REFERENCES media_files (id) ON DELETE CASCADE,
    file_hash TEXT NOT NULL,
    total_chars INTEGER NOT NULL DEFAULT 0,
    spine_count INTEGER NOT NULL DEFAULT 0,
    span_map_json TEXT NOT NULL,                            -- ordered spine items + span ranges + char offsets
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_kobo_span_maps_file_hash ON kobo_span_maps (media_file_id, file_hash);

CREATE TABLE kobo_snapshots (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_kobo_snapshots_user ON kobo_snapshots (user_id, created_at DESC);

CREATE TABLE kobo_synced_books (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    entitlement_id TEXT NOT NULL,
    snapshot_id TEXT REFERENCES kobo_snapshots (id) ON DELETE SET NULL,
    is_removed INTEGER NOT NULL DEFAULT 0,
    last_synced_at TEXT NOT NULL,
    PRIMARY KEY (user_id, work_id)
);

CREATE TABLE shelf_archives (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    shelf_id TEXT REFERENCES shelves (id) ON DELETE SET NULL,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    archived_at TEXT NOT NULL
);

CREATE INDEX idx_shelf_archives_user_time ON shelf_archives (user_id, archived_at DESC);

-- ============================================================================
-- B. Dedicated Protocol Credentials (OPDS 1.2, Komga API, KOReader Sync)
-- ============================================================================

CREATE TABLE protocol_credentials (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    protocol TEXT NOT NULL,                                 -- OPDS | KOMGA | KOREADER
    username TEXT NOT NULL,
    password_hash TEXT NOT NULL,                            -- Argon2id (Basic Auth)
    koreader_md5_hash TEXT,                                 -- MD5 hex for official KOReader plugin x-auth-key
    opds_sort_order TEXT NOT NULL DEFAULT 'added_desc',     -- 9 sort options
    opds_menu_json TEXT NOT NULL DEFAULT '["recent","popular","top_rated","random","libraries","authors","series","genres","tags","languages","formats","shelves","magic_shelves"]',
    is_active INTEGER NOT NULL DEFAULT 1,
    last_used_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_protocol_creds_proto_user ON protocol_credentials (protocol, username);
CREATE INDEX idx_protocol_creds_owner ON protocol_credentials (user_id, protocol);

-- ============================================================================
-- C. Send-to-eReader (Multi-SMTP / Gmail OAuth2, Devices & Persistent Delayed Auto-Send)
-- ============================================================================

CREATE TABLE email_providers (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    provider_type TEXT NOT NULL DEFAULT 'SMTP',             -- SMTP | GMAIL_OAUTH2
    host TEXT,
    port INTEGER NOT NULL DEFAULT 587,
    username TEXT,
    password_enc TEXT,                                      -- AES-256-GCM encrypted SMTP password or OAuth2 refresh/access token
    from_address TEXT NOT NULL,
    use_starttls INTEGER NOT NULL DEFAULT 1,
    use_ssl INTEGER NOT NULL DEFAULT 0,
    is_shared INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_email_providers_user ON email_providers (user_id, is_shared);

CREATE TABLE ereader_devices (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    provider_id TEXT REFERENCES email_providers (id) ON DELETE SET NULL,
    name TEXT NOT NULL,
    email TEXT NOT NULL,
    device_type TEXT NOT NULL DEFAULT 'KINDLE',             -- KINDLE | KOBO | POCKETBOOK | TOLINO | GENERIC
    preferred_format TEXT NOT NULL DEFAULT 'EPUB',          -- EPUB | MOBI | AZW3 | PDF
    custom_subject TEXT,                                    -- e.g. "convert"
    is_shared INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0,
    auto_send_enabled INTEGER NOT NULL DEFAULT 0,
    auto_send_delay_minutes INTEGER NOT NULL DEFAULT 5,     -- 1..60 min
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_ereader_devices_user ON ereader_devices (user_id, is_shared);

CREATE TABLE scheduled_auto_sends (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device_id TEXT NOT NULL REFERENCES ereader_devices (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    media_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | SENT | FAILED | CANCELLED
    send_after TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    sent_at TEXT,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_scheduled_auto_sends_due ON scheduled_auto_sends (status, send_after);

-- ============================================================================
-- D. Open RSS Feeds & Password-Protected Public Shares
-- ============================================================================

CREATE TABLE rss_feeds (
    id TEXT PRIMARY KEY,
    slug TEXT NOT NULL UNIQUE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    entity_type TEXT NOT NULL,                              -- WORK | PODCAST | SERIES | SHELF | PLAYLIST
    entity_id TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT,
    owner_name TEXT,
    owner_email TEXT,
    prevent_indexing INTEGER NOT NULL DEFAULT 1,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_rss_feeds_user ON rss_feeds (user_id);

CREATE TABLE public_shares (
    id TEXT PRIMARY KEY,
    slug TEXT NOT NULL UNIQUE,
    item_type TEXT NOT NULL,                                -- WORK | PODCAST_EPISODE
    item_id TEXT NOT NULL,
    password_hash TEXT,                                     -- optional Argon2id password
    is_downloadable INTEGER NOT NULL DEFAULT 0,
    accent_color TEXT,                                      -- extracted dominant cover hex color
    expires_at TEXT,                                        -- NULL = permanent
    view_count INTEGER NOT NULL DEFAULT 0,
    created_by TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_public_shares_owner ON public_shares (created_by, created_at DESC);

-- ============================================================================
-- E. Hardcover.app Sync & Kobo Annotation Link Columns
-- ============================================================================

ALTER TABLE user_work_progress ADD COLUMN hardcover_blacklist_progress INTEGER NOT NULL DEFAULT 0;
ALTER TABLE user_work_progress ADD COLUMN hardcover_blacklist_annotations INTEGER NOT NULL DEFAULT 0;

ALTER TABLE notebook_entries ADD COLUMN kobo_annotation_id TEXT;
ALTER TABLE notebook_entries ADD COLUMN hardcover_journal_id TEXT;

CREATE INDEX idx_notebook_kobo_ann ON notebook_entries (kobo_annotation_id) WHERE kobo_annotation_id IS NOT NULL;

CREATE TABLE hardcover_user_settings (
    user_id TEXT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    api_token_enc TEXT,
    sync_progress INTEGER NOT NULL DEFAULT 1,
    sync_annotations INTEGER NOT NULL DEFAULT 1,
    auto_fetch_ids INTEGER NOT NULL DEFAULT 0,
    last_synced_at TEXT,
    last_error TEXT,
    updated_at TEXT NOT NULL
);

CREATE TABLE hardcover_match_queue (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    candidate_hardcover_id TEXT NOT NULL,
    candidate_slug TEXT,
    candidate_title TEXT NOT NULL,
    candidate_author TEXT,
    confidence REAL NOT NULL DEFAULT 0.0,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | APPROVED | REJECTED
    created_at TEXT NOT NULL,
    reviewed_at TEXT
);

CREATE UNIQUE INDEX idx_hc_match_work_cand ON hardcover_match_queue (work_id, candidate_hardcover_id);

-- ============================================================================
-- F. Magic Link / QR Code Remote Login for E-Ink E-Readers
-- ============================================================================

CREATE TABLE remote_auth_tokens (
    id TEXT PRIMARY KEY,
    code TEXT NOT NULL UNIQUE,                              -- 6-char human code (e.g. A7K9M2)
    secret_hash TEXT NOT NULL UNIQUE,                       -- SHA-256 of poll secret
    user_id TEXT REFERENCES users (id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | APPROVED | CONSUMED | EXPIRED
    device_label TEXT,
    ip_address TEXT,
    expires_at TEXT NOT NULL,
    approved_at TEXT,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_remote_auth_expires ON remote_auth_tokens (expires_at);
