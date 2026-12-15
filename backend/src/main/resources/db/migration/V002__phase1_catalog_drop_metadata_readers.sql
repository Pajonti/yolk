-- Yolk Phase 1 Schema: Libraries, Unified Catalog, Dual-Slot Files, Metadata, Shelves, Magic Shelves, Readers & Notebook
-- Strict UTF-8 / ISO-8601 UTC timestamps / SQLite WAL + Foreign Keys ON

-- ============================================================================
-- A. Libraries, Roots & User Access
-- ============================================================================

CREATE TABLE libraries (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    media_type TEXT NOT NULL DEFAULT 'BOOK',                -- BOOK | COMIC | AUDIOBOOK | PODCAST | MIXED
    organization_mode TEXT NOT NULL DEFAULT 'BOOK_PER_FILE',-- BOOK_PER_FILE | BOOK_PER_FOLDER
    storage_policy TEXT NOT NULL DEFAULT 'SAFE_COPY_ON_WRITE', -- READ_ONLY | SAFE_COPY_ON_WRITE | IN_PLACE
    icon TEXT NOT NULL DEFAULT 'library',
    icon_type TEXT NOT NULL DEFAULT 'LUCIDE',
    display_order INTEGER NOT NULL DEFAULT 0,
    cover_aspect_ratio TEXT NOT NULL DEFAULT 'BOOK',        -- BOOK (1:1.6) | SQUARE (1:1)
    watch_enabled INTEGER NOT NULL DEFAULT 1,
    auto_scan_cron TEXT,
    file_naming_pattern TEXT,
    allowed_formats_json TEXT NOT NULL DEFAULT '[]',
    format_priority_json TEXT NOT NULL DEFAULT '["KEPUB","EPUB","AZW3","MOBI","PDF","CBZ","CBR","CB7","M4B","OPUS","MP3","FLAC"]',
    metadata_precedence_json TEXT NOT NULL DEFAULT '["sidecar_json","opf_file","embedded_tags","nfo_file","txt_files","folder_structure"]',
    metadata_provider_overrides_json TEXT NOT NULL DEFAULT '{}',
    settings_json TEXT NOT NULL DEFAULT '{}',
    last_scan_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE library_roots (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries (id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    media_slot TEXT NOT NULL DEFAULT 'ANY',                 -- ANY | EBOOK | AUDIOBOOK
    is_default INTEGER NOT NULL DEFAULT 0,
    last_health_status TEXT NOT NULL DEFAULT 'OK',
    created_at TEXT NOT NULL
);

CREATE INDEX idx_library_roots_library ON library_roots (library_id);

CREATE TABLE user_library_access (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    library_id TEXT NOT NULL REFERENCES libraries (id) ON DELETE CASCADE,
    granted_at TEXT NOT NULL,
    PRIMARY KEY (user_id, library_id)
);

CREATE INDEX idx_user_library_access_library ON user_library_access (library_id);

-- ============================================================================
-- B. Unified Catalog (Works, Editions, Dual-Slot MediaFiles, Comics, People, Series, Taxonomies)
-- ============================================================================

CREATE TABLE works (
    id TEXT PRIMARY KEY,
    uuid TEXT NOT NULL UNIQUE,
    library_id TEXT NOT NULL REFERENCES libraries (id) ON DELETE CASCADE,
    library_root_id TEXT REFERENCES library_roots (id) ON DELETE SET NULL,
    media_mode TEXT NOT NULL DEFAULT 'EBOOK',               -- EBOOK | COMIC | AUDIOBOOK | BOTH | PHYSICAL
    is_physical INTEGER NOT NULL DEFAULT 0,
    title TEXT NOT NULL,
    sort_title TEXT NOT NULL,
    subtitle TEXT,
    description TEXT,
    publisher TEXT,
    published_date TEXT,
    published_year INTEGER,
    page_count INTEGER,
    language TEXT,
    age_rating INTEGER,                                     -- numeric ceiling (0, 7, 12, 16, 18) for strict restriction checks
    content_rating TEXT,
    explicit INTEGER NOT NULL DEFAULT 0,
    abridged INTEGER NOT NULL DEFAULT 0,
    duration_seconds REAL,
    book_cover_path TEXT,
    book_cover_hash TEXT,
    audio_cover_path TEXT,
    audio_cover_hash TEXT,
    metadata_match_score REAL NOT NULL DEFAULT 0.0,
    sidecar_sync_status TEXT NOT NULL DEFAULT 'NOT_APPLICABLE',
    monitored INTEGER NOT NULL DEFAULT 0,
    excluded INTEGER NOT NULL DEFAULT 0,
    acquisition_status TEXT NOT NULL DEFAULT 'NONE',        -- NONE | WANTED | IMPORTED | SKIPPED
    locked_fields_json TEXT NOT NULL DEFAULT '[]',
    similar_works_json TEXT NOT NULL DEFAULT '[]',
    is_missing INTEGER NOT NULL DEFAULT 0,
    is_invalid INTEGER NOT NULL DEFAULT 0,
    fts_authors_text TEXT NOT NULL DEFAULT '',
    fts_series_text TEXT NOT NULL DEFAULT '',
    fts_taxonomies_text TEXT NOT NULL DEFAULT '',
    fts_identifiers_text TEXT NOT NULL DEFAULT '',
    added_at TEXT NOT NULL,
    scanned_at TEXT,
    updated_at TEXT NOT NULL,
    deleted_at TEXT
);

CREATE INDEX idx_works_library_active ON works (library_id, deleted_at, is_missing);
CREATE INDEX idx_works_added_keyset ON works (added_at DESC, id DESC);
CREATE INDEX idx_works_sort_title_keyset ON works (sort_title ASC, id ASC);
CREATE INDEX idx_works_published_year ON works (published_year);
CREATE INDEX idx_works_language ON works (language);
CREATE INDEX idx_works_media_mode ON works (media_mode);

CREATE TABLE editions (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    provider TEXT NOT NULL DEFAULT 'LOCAL',
    foreign_id TEXT,
    title TEXT,
    isbn10 TEXT,
    isbn13 TEXT,
    asin TEXT,
    publisher TEXT,
    publish_date TEXT,
    page_count INTEGER,
    language TEXT,
    format TEXT,
    narrator TEXT,
    duration_seconds REAL,
    cover_url TEXT,
    is_primary INTEGER NOT NULL DEFAULT 0,
    locked_fields_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_editions_work ON editions (work_id);
CREATE INDEX idx_editions_isbn13 ON editions (isbn13);
CREATE INDEX idx_editions_isbn10 ON editions (isbn10);
CREATE INDEX idx_editions_asin ON editions (asin);

CREATE TABLE media_files (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    slot TEXT NOT NULL DEFAULT 'EBOOK',                     -- EBOOK | COMIC | AUDIOBOOK
    role TEXT NOT NULL DEFAULT 'PRIMARY',                   -- PRIMARY | ALTERNATIVE | SUPPLEMENTARY
    is_folder_based INTEGER NOT NULL DEFAULT 0,
    file_type TEXT NOT NULL,                                -- EPUB | KEPUB | PDF | MOBI | AZW3 | FB2 | CBZ | CBR | CB7 | CBT | M4B | MP3 | FLAC | OPUS | ...
    extension TEXT NOT NULL,
    archive_type TEXT,
    is_fixed_layout INTEGER NOT NULL DEFAULT 0,
    rel_path TEXT NOT NULL,
    file_name TEXT NOT NULL,
    size_bytes INTEGER NOT NULL DEFAULT 0,
    inode INTEGER,
    mtime_ms INTEGER NOT NULL DEFAULT 0,
    duration_seconds REAL,
    bitrate INTEGER,
    sample_rate INTEGER,
    channels INTEGER,
    codec TEXT,
    chapter_count INTEGER NOT NULL DEFAULT 0,
    chapters_json TEXT NOT NULL DEFAULT '[]',
    audio_tracks_json TEXT NOT NULL DEFAULT '[]',
    manually_verified INTEGER NOT NULL DEFAULT 0,
    is_missing INTEGER NOT NULL DEFAULT 0,
    added_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_media_files_work ON media_files (work_id);
CREATE INDEX idx_media_files_rel_path ON media_files (rel_path);
CREATE INDEX idx_media_files_inode ON media_files (inode) WHERE inode IS NOT NULL;

CREATE TABLE file_checksums (
    id TEXT PRIMARY KEY,
    media_file_id TEXT NOT NULL REFERENCES media_files (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    algorithm TEXT NOT NULL,                                -- KOREADER_MD5 | SHA256
    checksum TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_file_checksums_lookup ON file_checksums (algorithm, checksum);
CREATE INDEX idx_file_checksums_media_file ON file_checksums (media_file_id);

CREATE TABLE work_identifiers (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    edition_id TEXT REFERENCES editions (id) ON DELETE SET NULL,
    provider_type TEXT NOT NULL,                            -- isbn13 | isbn10 | asin | hardcover_id | openlibrary | google | bnf | dnb | comicvine | audible | ...
    external_id TEXT NOT NULL,
    rating REAL,
    review_count INTEGER,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_work_identifiers_unique ON work_identifiers (work_id, provider_type, external_id);
CREATE INDEX idx_work_identifiers_lookup ON work_identifiers (provider_type, external_id);

CREATE TABLE comic_metadata (
    work_id TEXT PRIMARY KEY REFERENCES works (id) ON DELETE CASCADE,
    issue_number TEXT,
    volume_name TEXT,
    volume_number INTEGER,
    story_arc TEXT,
    story_arc_number TEXT,
    alternate_series TEXT,
    alternate_issue TEXT,
    imprint TEXT,
    comic_format TEXT,
    black_and_white INTEGER NOT NULL DEFAULT 0,
    is_manga INTEGER NOT NULL DEFAULT 0,
    reading_direction TEXT NOT NULL DEFAULT 'LTR',          -- LTR | RTL
    web_link TEXT,
    notes TEXT,
    locked_fields_json TEXT NOT NULL DEFAULT '[]',
    updated_at TEXT NOT NULL
);

CREATE TABLE contributors (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    sort_name TEXT NOT NULL,
    normalized_name TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'AUTHOR',                    -- AUTHOR | NARRATOR | COMIC_CREATOR
    description TEXT,
    image_path TEXT,
    image_attribution TEXT,
    bio_attribution TEXT,
    monitored INTEGER NOT NULL DEFAULT 0,
    monitor_mode TEXT NOT NULL DEFAULT 'none',
    locked_fields_json TEXT NOT NULL DEFAULT '[]',
    last_synced_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_contributors_norm_kind ON contributors (normalized_name, kind);
CREATE INDEX idx_contributors_sort ON contributors (sort_name);

CREATE TABLE contributor_aliases (
    id TEXT PRIMARY KEY,
    contributor_id TEXT NOT NULL REFERENCES contributors (id) ON DELETE CASCADE,
    alias_name TEXT NOT NULL,
    normalized_alias TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_contributor_aliases_unique ON contributor_aliases (contributor_id, normalized_alias);

CREATE TABLE contributor_identifiers (
    id TEXT PRIMARY KEY,
    contributor_id TEXT NOT NULL REFERENCES contributors (id) ON DELETE CASCADE,
    provider_type TEXT NOT NULL,
    external_id TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_contributor_identifiers_unique ON contributor_identifiers (contributor_id, provider_type, external_id);

CREATE TABLE work_contributors (
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    contributor_id TEXT NOT NULL REFERENCES contributors (id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'AUTHOR',                    -- AUTHOR | NARRATOR | WRITER | PENCILLER | INKER | COLORIST | LETTERER | COVER_ARTIST | EDITOR
    sort_order INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (work_id, contributor_id, role)
);

CREATE INDEX idx_work_contributors_contributor ON work_contributors (contributor_id);

CREATE TABLE series (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    sort_title TEXT NOT NULL,
    normalized_title TEXT NOT NULL UNIQUE,
    description TEXT,
    foreign_id TEXT,
    provider TEXT,
    hardcover_id TEXT,
    hardcover_slug TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_series_sort ON series (sort_title);

CREATE TABLE series_aliases (
    id TEXT PRIMARY KEY,
    series_id TEXT NOT NULL REFERENCES series (id) ON DELETE CASCADE,
    alias_title TEXT NOT NULL,
    normalized_alias TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_series_aliases_unique ON series_aliases (series_id, normalized_alias);

CREATE TABLE work_series (
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    series_id TEXT NOT NULL REFERENCES series (id) ON DELETE CASCADE,
    position_str TEXT,
    position_num REAL,
    source TEXT NOT NULL DEFAULT 'LOCAL',
    PRIMARY KEY (work_id, series_id)
);

CREATE INDEX idx_work_series_series_pos ON work_series (series_id, position_num, position_str);

CREATE TABLE taxonomies (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,                                     -- CATEGORY | TAG | MOOD | COMIC_CHARACTER | COMIC_TEAM | COMIC_LOCATION
    name TEXT NOT NULL,
    normalized_name TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_taxonomies_kind_norm ON taxonomies (kind, normalized_name);

CREATE TABLE work_taxonomies (
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    taxonomy_id TEXT NOT NULL REFERENCES taxonomies (id) ON DELETE CASCADE,
    PRIMARY KEY (work_id, taxonomy_id)
);

CREATE INDEX idx_work_taxonomies_tax ON work_taxonomies (taxonomy_id);

CREATE TABLE public_reviews (
    id TEXT PRIMARY KEY,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    provider TEXT NOT NULL,
    reviewer_name TEXT,
    title TEXT,
    rating REAL,
    review_date TEXT,
    body TEXT NOT NULL,
    country TEXT,
    spoiler INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_public_reviews_work ON public_reviews (work_id);

-- Native SQLite FTS5 index for works (unicode61 remove_diacritics 2)
CREATE VIRTUAL TABLE works_fts USING fts5(
    work_id UNINDEXED,
    title,
    subtitle,
    description,
    publisher,
    authors_text,
    series_text,
    taxonomies_text,
    identifiers_text,
    tokenize='unicode61 remove_diacritics 2'
);

CREATE TRIGGER trg_works_fts_ai AFTER INSERT ON works BEGIN
    INSERT INTO works_fts (work_id, title, subtitle, description, publisher, authors_text, series_text, taxonomies_text, identifiers_text)
    VALUES (
        new.id,
        coalesce(new.title, ''),
        coalesce(new.subtitle, ''),
        coalesce(new.description, ''),
        coalesce(new.publisher, ''),
        coalesce(new.fts_authors_text, ''),
        coalesce(new.fts_series_text, ''),
        coalesce(new.fts_taxonomies_text, ''),
        coalesce(new.fts_identifiers_text, '')
    );
END;

CREATE TRIGGER trg_works_fts_au AFTER UPDATE ON works BEGIN
    DELETE FROM works_fts WHERE work_id = old.id;
    INSERT INTO works_fts (work_id, title, subtitle, description, publisher, authors_text, series_text, taxonomies_text, identifiers_text)
    VALUES (
        new.id,
        coalesce(new.title, ''),
        coalesce(new.subtitle, ''),
        coalesce(new.description, ''),
        coalesce(new.publisher, ''),
        coalesce(new.fts_authors_text, ''),
        coalesce(new.fts_series_text, ''),
        coalesce(new.fts_taxonomies_text, ''),
        coalesce(new.fts_identifiers_text, '')
    );
END;

CREATE TRIGGER trg_works_fts_ad AFTER DELETE ON works BEGIN
    DELETE FROM works_fts WHERE work_id = old.id;
END;

-- ============================================================================
-- C. Shelves & Magic Shelves
-- ============================================================================

CREATE TABLE shelves (
    id TEXT PRIMARY KEY,
    uuid TEXT NOT NULL UNIQUE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    description TEXT,
    icon TEXT NOT NULL DEFAULT 'bookmark',
    icon_type TEXT NOT NULL DEFAULT 'LUCIDE',
    is_public INTEGER NOT NULL DEFAULT 0,
    sort_json TEXT NOT NULL DEFAULT '{"field":"manual","dir":"asc"}',
    kobo_sync INTEGER NOT NULL DEFAULT 0,
    opds_exposed INTEGER NOT NULL DEFAULT 1,
    shelf_type TEXT NOT NULL DEFAULT 'STANDARD',            -- STANDARD | KOBO
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_shelves_user ON shelves (user_id);

CREATE TABLE shelf_items (
    shelf_id TEXT NOT NULL REFERENCES shelves (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    sort_order INTEGER NOT NULL DEFAULT 0,
    added_at TEXT NOT NULL,
    PRIMARY KEY (shelf_id, work_id)
);

CREATE INDEX idx_shelf_items_order ON shelf_items (shelf_id, sort_order);

CREATE TABLE magic_shelves (
    id TEXT PRIMARY KEY,
    user_id TEXT REFERENCES users (id) ON DELETE CASCADE,   -- NULL for built-in system templates
    name TEXT NOT NULL,
    description TEXT,
    icon TEXT NOT NULL DEFAULT 'sparkles',
    icon_type TEXT NOT NULL DEFAULT 'LUCIDE',
    is_public INTEGER NOT NULL DEFAULT 0,
    is_system INTEGER NOT NULL DEFAULT 0,
    template_key TEXT UNIQUE,
    filter_json TEXT NOT NULL,
    sort_json TEXT NOT NULL DEFAULT '{"field":"added_at","dir":"desc"}',
    kobo_sync INTEGER NOT NULL DEFAULT 0,
    opds_exposed INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_magic_shelves_user ON magic_shelves (user_id);

CREATE TABLE magic_shelf_cache (
    shelf_id TEXT NOT NULL REFERENCES magic_shelves (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    work_ids_json TEXT NOT NULL,
    book_count INTEGER NOT NULL DEFAULT 0,
    computed_date_utc TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (shelf_id, user_id)
);

CREATE TABLE hidden_magic_shelf_templates (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    template_key TEXT NOT NULL,
    hidden_at TEXT NOT NULL,
    PRIMARY KEY (user_id, template_key)
);

-- ============================================================================
-- D. Reading Progress, Consumption Sessions, Unified Notebook, Prefs & Fonts
-- ============================================================================

CREATE TABLE user_work_progress (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    read_status TEXT NOT NULL DEFAULT 'UNSET',              -- UNREAD | READING | RE_READING | READ | PARTIALLY_READ | PAUSED | WONT_READ | ABANDONED | UNSET
    is_archived INTEGER NOT NULL DEFAULT 0,
    hide_from_continue INTEGER NOT NULL DEFAULT 0,
    personal_rating REAL,
    progress_percent REAL NOT NULL DEFAULT 0.0,
    date_started TEXT,
    date_finished TEXT,
    times_started INTEGER NOT NULL DEFAULT 0,
    last_read_at TEXT,
    status_modified_at TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (user_id, work_id)
);

CREATE INDEX idx_user_work_progress_recent ON user_work_progress (user_id, last_read_at DESC);
CREATE INDEX idx_user_work_progress_status ON user_work_progress (user_id, read_status);

CREATE TABLE user_file_progress (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    media_file_id TEXT NOT NULL REFERENCES media_files (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    position_data TEXT,                                     -- EPUB CFI | page number | audio seconds
    position_href TEXT,
    progress_percent REAL NOT NULL DEFAULT 0.0,
    content_source_progress_percent REAL,
    current_time_seconds REAL,
    duration_seconds REAL,
    track_index INTEGER,
    tts_position_cfi TEXT,
    source TEXT NOT NULL DEFAULT 'WEB',                     -- WEB | KOBO | KOREADER | MOBILE
    device_name TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (user_id, media_file_id)
);

CREATE INDEX idx_user_file_progress_work ON user_file_progress (user_id, work_id);

CREATE TABLE user_hidden_series (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    series_id TEXT NOT NULL REFERENCES series (id) ON DELETE CASCADE,
    hidden_at TEXT NOT NULL,
    PRIMARY KEY (user_id, series_id)
);

CREATE TABLE consumption_sessions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    item_type TEXT NOT NULL DEFAULT 'WORK',                 -- WORK | PODCAST_EPISODE
    item_id TEXT NOT NULL,
    media_type TEXT NOT NULL,                               -- EBOOK | PDF | COMIC | AUDIOBOOK | PODCAST
    device_id TEXT,
    play_method TEXT NOT NULL DEFAULT 'WEB_READER',
    start_time TEXT NOT NULL,
    end_time TEXT NOT NULL,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    start_position TEXT,
    end_position TEXT,
    progress_delta REAL NOT NULL DEFAULT 0.0,
    date_ymd TEXT NOT NULL,
    day_of_week INTEGER NOT NULL,
    metadata_snapshot_json TEXT NOT NULL DEFAULT '{}'
);

CREATE INDEX idx_consumption_sessions_user_date ON consumption_sessions (user_id, date_ymd DESC);

CREATE TABLE notebook_entries (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    media_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    entry_type TEXT NOT NULL,                               -- HIGHLIGHT | NOTE | BOOKMARK | PDF_ANNOTATION
    anchor_type TEXT NOT NULL,                              -- CFI | PAGE | AUDIO_MS | PDF_JSON
    anchor_value TEXT NOT NULL,
    track_index INTEGER,
    selected_text TEXT,
    note_content TEXT,
    title TEXT,
    style TEXT NOT NULL DEFAULT 'highlight',                -- highlight | underline | strikethrough | outline
    color TEXT NOT NULL DEFAULT 'amber',                    -- yellow | amber | emerald | blue | violet | rose
    chapter_title TEXT,
    priority INTEGER NOT NULL DEFAULT 0,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_notebook_user_work ON notebook_entries (user_id, work_id, created_at DESC);
CREATE INDEX idx_notebook_user_updated ON notebook_entries (user_id, updated_at DESC);

CREATE TABLE reader_preferences (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    scope_type TEXT NOT NULL DEFAULT 'GLOBAL',              -- GLOBAL | WORK
    work_id TEXT REFERENCES works (id) ON DELETE CASCADE,
    reader_kind TEXT NOT NULL,                              -- EBOOK | PDF | COMIC | AUDIO
    prefs_json TEXT NOT NULL DEFAULT '{}',
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_reader_prefs_unique
    ON reader_preferences (user_id, scope_type, coalesce(work_id, ''), reader_kind);

CREATE TABLE custom_fonts (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    family_name TEXT NOT NULL,
    file_name TEXT NOT NULL,
    stored_path TEXT NOT NULL,
    mime_type TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_custom_fonts_user ON custom_fonts (user_id);

-- ============================================================================
-- E. Yolk Drop, Unmatched Units, Metadata Review Queue & Custom Providers
-- ============================================================================

CREATE TABLE drop_files (
    id TEXT PRIMARY KEY,
    file_path TEXT NOT NULL UNIQUE,
    file_name TEXT NOT NULL,
    extension TEXT NOT NULL,
    detected_format TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING_REVIEW',          -- PENDING_REVIEW | PROCESSING | FINALIZED | FAILED | REJECTED
    target_user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    target_library_id TEXT REFERENCES libraries (id) ON DELETE SET NULL,
    original_meta_json TEXT NOT NULL DEFAULT '{}',
    fetched_meta_json TEXT,
    final_work_id TEXT REFERENCES works (id) ON DELETE SET NULL,
    error_message TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_drop_files_status ON drop_files (status, created_at DESC);

CREATE TABLE unmatched_units (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries (id) ON DELETE CASCADE,
    path TEXT NOT NULL UNIQUE,
    media_type TEXT NOT NULL,
    guessed_author TEXT,
    guessed_title TEXT,
    series_hint TEXT,
    is_ignored INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_unmatched_units_library ON unmatched_units (library_id, is_ignored);

CREATE TABLE metadata_review_queue (
    id TEXT PRIMARY KEY,
    job_id TEXT,
    work_id TEXT NOT NULL REFERENCES works (id) ON DELETE CASCADE,
    provider TEXT NOT NULL,
    confidence REAL NOT NULL DEFAULT 0.0,
    candidates_json TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',                 -- PENDING | APPROVED | REJECTED
    created_at TEXT NOT NULL,
    resolved_at TEXT
);

CREATE INDEX idx_metadata_review_status ON metadata_review_queue (status, created_at DESC);

CREATE TABLE custom_metadata_providers (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    media_type TEXT NOT NULL DEFAULT 'BOOK',                -- BOOK | COMIC | AUDIOBOOK | ALL
    base_url TEXT NOT NULL,
    auth_header_enc TEXT,
    enabled INTEGER NOT NULL DEFAULT 1,
    priority INTEGER NOT NULL DEFAULT 50,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

-- ============================================================================
-- Seed 6 System Magic Shelf Templates (hideable per user)
-- ============================================================================

INSERT INTO magic_shelves (id, user_id, name, description, icon, is_public, is_system, template_key, filter_json, sort_json, created_at, updated_at) VALUES
('sys-ms-recent', NULL, 'Ajouts récents (30j)', 'Œuvres ajoutées au cours des 30 derniers jours', 'clock', 1, 1, 'RECENTLY_ADDED',
 '{"op":"AND","rules":[{"field":"added_at","operator":"within_last","value":30}]}', '{"field":"added_at","dir":"desc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('sys-ms-reading', NULL, 'En cours de lecture', 'Œuvres actuellement en cours ou en relecture', 'book-open', 1, 1, 'CURRENTLY_READING',
 '{"op":"AND","rules":[{"field":"read_status","operator":"in","value":["READING","RE_READING"]}]}', '{"field":"last_read_at","dir":"desc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('sys-ms-unread', NULL, 'À lire', 'Œuvres non lues ou sans statut', 'inbox', 1, 1, 'TO_READ',
 '{"op":"AND","rules":[{"field":"read_status","operator":"in","value":["UNREAD","UNSET"]}]}', '{"field":"added_at","dir":"desc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('sys-ms-top-rated', NULL, 'Mieux notés', 'Œuvres notées 4 étoiles ou plus', 'star', 1, 1, 'TOP_RATED',
 '{"op":"AND","rules":[{"field":"personal_rating","operator":"gte","value":4}]}', '{"field":"personal_rating","dir":"desc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('sys-ms-next-series', NULL, 'Tomes suivants non lus', 'Prochain tome non lu de chaque série commencée', 'list-ordered', 1, 1, 'NEXT_UNREAD_IN_SERIES',
 '{"op":"AND","rules":[{"field":"series_position","operator":"eq","value":"next_unread"}]}', '{"field":"sort_title","dir":"asc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
('sys-ms-series-gaps', NULL, 'Trous dans mes séries', 'Séries possédées comportant un numéro manquant', 'alert-triangle', 1, 1, 'SERIES_GAPS',
 '{"op":"AND","rules":[{"field":"series_gaps","operator":"eq","value":"any_gap"}]}', '{"field":"sort_title","dir":"asc"}', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');
