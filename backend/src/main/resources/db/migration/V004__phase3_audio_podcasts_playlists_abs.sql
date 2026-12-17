-- Yolk Phase 3 Schema: Audio HLS Playback Sessions, Podcasts, Polymorphic Playlists & /abs Adapter Tokens

-- ============================================================================
-- A. Podcasts & Episodes + Native FTS5 Index
-- ============================================================================

CREATE TABLE podcasts (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries (id) ON DELETE CASCADE,
    rel_path TEXT NOT NULL,
    title TEXT NOT NULL,
    sort_title TEXT NOT NULL,
    author TEXT,
    description TEXT,
    feed_url TEXT NOT NULL,
    image_url TEXT,
    cover_path TEXT,
    itunes_id TEXT,
    itunes_page_url TEXT,
    language TEXT,
    podcast_type TEXT NOT NULL DEFAULT 'episodic',          -- episodic | serial
    explicit INTEGER NOT NULL DEFAULT 0,
    auto_download INTEGER NOT NULL DEFAULT 0,
    auto_download_cron TEXT NOT NULL DEFAULT '0 0 * * *',   -- 5-field cron (minute hour dom month dow)
    max_episodes_to_keep INTEGER NOT NULL DEFAULT 0,        -- 0 = unlimited
    max_new_episodes INTEGER NOT NULL DEFAULT 3,
    last_episode_check_at TEXT,
    failed_check_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    tags_json TEXT NOT NULL DEFAULT '[]',
    genres_json TEXT NOT NULL DEFAULT '[]',
    added_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_podcasts_library ON podcasts (library_id, sort_title);
CREATE UNIQUE INDEX idx_podcasts_library_feed ON podcasts (library_id, feed_url);

CREATE TABLE podcast_episodes (
    id TEXT PRIMARY KEY,
    podcast_id TEXT NOT NULL REFERENCES podcasts (id) ON DELETE CASCADE,
    guid TEXT NOT NULL,
    season TEXT,
    episode_number TEXT,
    episode_type TEXT NOT NULL DEFAULT 'full',              -- full | trailer | bonus
    title TEXT NOT NULL,
    subtitle TEXT,
    description TEXT,
    pub_date TEXT,
    published_at TEXT,
    enclosure_url TEXT,
    enclosure_size_bytes INTEGER NOT NULL DEFAULT 0,
    enclosure_type TEXT,
    file_path TEXT,
    file_size_bytes INTEGER NOT NULL DEFAULT 0,
    duration_seconds REAL NOT NULL DEFAULT 0.0,
    audio_meta_json TEXT NOT NULL DEFAULT '{}',
    chapters_json TEXT NOT NULL DEFAULT '[]',
    is_downloaded INTEGER NOT NULL DEFAULT 0,
    added_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_podcast_episodes_guid ON podcast_episodes (podcast_id, guid);
CREATE INDEX idx_podcast_episodes_pub ON podcast_episodes (podcast_id, published_at DESC);

CREATE VIRTUAL TABLE podcasts_fts USING fts5(
    podcast_id UNINDEXED,
    title,
    author,
    description,
    tokenize = 'unicode61 remove_diacritics 2'
);

CREATE TRIGGER trg_podcasts_fts_insert AFTER INSERT ON podcasts BEGIN
    INSERT INTO podcasts_fts(podcast_id, title, author, description)
    VALUES (NEW.id, COALESCE(NEW.title, ''), COALESCE(NEW.author, ''), COALESCE(NEW.description, ''));
END;

CREATE TRIGGER trg_podcasts_fts_update AFTER UPDATE ON podcasts BEGIN
    DELETE FROM podcasts_fts WHERE podcast_id = OLD.id;
    INSERT INTO podcasts_fts(podcast_id, title, author, description)
    VALUES (NEW.id, COALESCE(NEW.title, ''), COALESCE(NEW.author, ''), COALESCE(NEW.description, ''));
END;

CREATE TRIGGER trg_podcasts_fts_delete AFTER DELETE ON podcasts BEGIN
    DELETE FROM podcasts_fts WHERE podcast_id = OLD.id;
END;

-- ============================================================================
-- B. Polymorphic Audio Playlists (Audiobooks + Podcast Episodes)
-- ============================================================================

CREATE TABLE playlists (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    library_id TEXT REFERENCES libraries (id) ON DELETE SET NULL,
    name TEXT NOT NULL,
    description TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_playlists_user ON playlists (user_id, name);

CREATE TABLE playlist_items (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists (id) ON DELETE CASCADE,
    item_type TEXT NOT NULL,                                -- WORK | PODCAST_EPISODE
    item_id TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    added_at TEXT NOT NULL
);

CREATE INDEX idx_playlist_items_order ON playlist_items (playlist_id, sort_order ASC);
CREATE UNIQUE INDEX idx_playlist_items_unique ON playlist_items (playlist_id, item_type, item_id);

-- ============================================================================
-- C. Podcast Episode Progress & Active Audio Playback Sessions (Web & /abs)
-- ============================================================================

CREATE TABLE user_episode_progress (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    podcast_episode_id TEXT NOT NULL REFERENCES podcast_episodes (id) ON DELETE CASCADE,
    current_time_seconds REAL NOT NULL DEFAULT 0.0,
    duration_seconds REAL NOT NULL DEFAULT 0.0,
    progress_percent REAL NOT NULL DEFAULT 0.0,
    is_finished INTEGER NOT NULL DEFAULT 0,
    finished_at TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (user_id, podcast_episode_id)
);

CREATE INDEX idx_user_episode_progress_updated ON user_episode_progress (user_id, updated_at DESC);

CREATE TABLE playback_sessions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    item_type TEXT NOT NULL DEFAULT 'WORK',                 -- WORK | PODCAST_EPISODE
    work_id TEXT REFERENCES works (id) ON DELETE CASCADE,
    podcast_episode_id TEXT REFERENCES podcast_episodes (id) ON DELETE CASCADE,
    media_file_id TEXT REFERENCES media_files (id) ON DELETE SET NULL,
    play_method TEXT NOT NULL DEFAULT 'DIRECT',             -- DIRECT | HLS | LOCAL
    device_id TEXT,
    device_name TEXT,
    device_os TEXT,
    client_name TEXT,
    current_time_seconds REAL NOT NULL DEFAULT 0.0,
    duration_seconds REAL NOT NULL DEFAULT 0.0,
    start_time_seconds REAL NOT NULL DEFAULT 0.0,
    time_listening_seconds REAL NOT NULL DEFAULT 0.0,
    hls_offset_seconds REAL NOT NULL DEFAULT 0.0,
    media_metadata_json TEXT NOT NULL DEFAULT '{}',
    is_active INTEGER NOT NULL DEFAULT 1,
    started_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_playback_sessions_user_active ON playback_sessions (user_id, is_active, updated_at DESC);

-- ============================================================================
-- D. Dedicated Bearer Tokens for Audiobookshelf-Compatible REST Adapter (/abs)
-- ============================================================================

CREATE TABLE abs_tokens (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    session_epoch INTEGER NOT NULL DEFAULT 1,
    device_name TEXT,
    expires_at TEXT NOT NULL,
    last_used_at TEXT,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_abs_tokens_user ON abs_tokens (user_id);
