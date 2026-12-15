-- Yolk Phase 0 Schema: Core Security, Users, Sessions, Settings, Audit, Logs & Tasks
-- Strict UTF-8 / ISO-8601 UTC timestamps / SQLite WAL + Foreign Keys ON

CREATE TABLE users (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL UNIQUE COLLATE NOCASE,
    display_name TEXT,
    email TEXT,
    password_hash TEXT,
    role_preset TEXT NOT NULL DEFAULT 'USER',
    is_active INTEGER NOT NULL DEFAULT 1,
    is_locked INTEGER NOT NULL DEFAULT 0,
    must_change_password INTEGER NOT NULL DEFAULT 0,
    session_epoch INTEGER NOT NULL DEFAULT 1,
    provisioning_method TEXT NOT NULL DEFAULT 'LOCAL',
    oidc_subject TEXT,
    oidc_issuer TEXT,
    locale TEXT NOT NULL DEFAULT 'fr',
    theme TEXT NOT NULL DEFAULT 'system',
    theme_accent TEXT NOT NULL DEFAULT 'emerald',
    oled_dark INTEGER NOT NULL DEFAULT 0,
    ui_font TEXT NOT NULL DEFAULT 'default',
    auto_approve_requests INTEGER,
    auto_approve_daily_limit INTEGER,
    avatar_path TEXT,
    last_seen_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX idx_users_oidc_identity
    ON users (oidc_issuer, oidc_subject)
    WHERE oidc_issuer IS NOT NULL AND oidc_subject IS NOT NULL;

CREATE TABLE user_permissions (
    user_id TEXT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    is_admin INTEGER NOT NULL DEFAULT 0,
    can_read INTEGER NOT NULL DEFAULT 1,
    can_listen INTEGER NOT NULL DEFAULT 1,
    can_download INTEGER NOT NULL DEFAULT 1,
    can_send_email INTEGER NOT NULL DEFAULT 0,
    can_share_public INTEGER NOT NULL DEFAULT 0,
    can_create_rss INTEGER NOT NULL DEFAULT 0,
    can_upload INTEGER NOT NULL DEFAULT 0,
    can_edit_metadata INTEGER NOT NULL DEFAULT 0,
    can_bulk_edit INTEGER NOT NULL DEFAULT 0,
    can_delete_book INTEGER NOT NULL DEFAULT 0,
    can_manage_library INTEGER NOT NULL DEFAULT 0,
    can_access_drop INTEGER NOT NULL DEFAULT 0,
    can_organize_files INTEGER NOT NULL DEFAULT 0,
    can_run_tools INTEGER NOT NULL DEFAULT 0,
    can_manage_public_shelves INTEGER NOT NULL DEFAULT 0,
    can_request INTEGER NOT NULL DEFAULT 0,
    can_auto_approve_request INTEGER NOT NULL DEFAULT 0,
    can_manage_requests INTEGER NOT NULL DEFAULT 0,
    can_manage_acquisition INTEGER NOT NULL DEFAULT 0,
    can_sync_kobo INTEGER NOT NULL DEFAULT 0,
    can_sync_koreader INTEGER NOT NULL DEFAULT 0,
    can_access_opds INTEGER NOT NULL DEFAULT 0,
    can_access_komga INTEGER NOT NULL DEFAULT 0,
    can_view_own_stats INTEGER NOT NULL DEFAULT 1,
    can_view_library_stats INTEGER NOT NULL DEFAULT 0,
    can_manage_fonts_icons INTEGER NOT NULL DEFAULT 0,
    can_access_tasks INTEGER NOT NULL DEFAULT 0,
    can_manage_metadata_config INTEGER NOT NULL DEFAULT 0,
    can_manage_global_settings INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE content_restrictions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    restriction_type TEXT NOT NULL,
    mode TEXT NOT NULL,
    target_value TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_content_restrictions_user ON content_restrictions (user_id);

CREATE TABLE user_sessions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    refresh_token_hash TEXT NOT NULL,
    last_refresh_token_hash TEXT,
    last_refresh_grace_until TEXT,
    session_epoch INTEGER NOT NULL,
    user_agent TEXT,
    device_label TEXT,
    ip_address TEXT,
    remember_me INTEGER NOT NULL DEFAULT 0,
    expires_at TEXT NOT NULL,
    last_used_at TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_user_sessions_user ON user_sessions (user_id);
CREATE INDEX idx_user_sessions_refresh ON user_sessions (refresh_token_hash);
CREATE INDEX idx_user_sessions_last_refresh ON user_sessions (last_refresh_token_hash);

CREATE TABLE session_revocations (
    token_hash TEXT PRIMARY KEY,
    expires_at TEXT NOT NULL,
    revoked_at TEXT NOT NULL
);

CREATE INDEX idx_session_revocations_expires ON session_revocations (expires_at);

CREATE TABLE oidc_sessions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    user_session_id TEXT REFERENCES user_sessions (id) ON DELETE SET NULL,
    oidc_sid TEXT,
    oidc_sub TEXT NOT NULL,
    oidc_issuer TEXT NOT NULL,
    id_token_hint TEXT,
    revoked INTEGER NOT NULL DEFAULT 0,
    expires_at TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_oidc_sessions_sid ON oidc_sessions (oidc_sid);
CREATE INDEX idx_oidc_sessions_sub ON oidc_sessions (oidc_issuer, oidc_sub);

CREATE TABLE oidc_group_mappings (
    id TEXT PRIMARY KEY,
    group_name TEXT NOT NULL UNIQUE,
    role_preset TEXT NOT NULL DEFAULT 'USER',
    permissions_json TEXT NOT NULL DEFAULT '{}',
    library_ids_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE api_keys (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_by_user_id TEXT REFERENCES users (id) ON DELETE SET NULL,
    name TEXT NOT NULL,
    description TEXT,
    key_prefix TEXT NOT NULL,
    key_hash TEXT NOT NULL UNIQUE,
    is_active INTEGER NOT NULL DEFAULT 1,
    expires_at TEXT,
    last_used_at TEXT,
    created_at TEXT NOT NULL
);

CREATE INDEX idx_api_keys_user ON api_keys (user_id);

CREATE TABLE settings (
    key TEXT PRIMARY KEY,
    value TEXT,
    is_secret INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    updated_by TEXT
);

CREATE TABLE user_settings (
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    setting_key TEXT NOT NULL,
    setting_value TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (user_id, setting_key)
);

CREATE TABLE audit_logs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp TEXT NOT NULL,
    action TEXT NOT NULL,
    severity TEXT NOT NULL DEFAULT 'INFO',
    actor_user_id TEXT,
    actor_username TEXT,
    target_type TEXT,
    target_id TEXT,
    ip_address TEXT,
    user_agent TEXT,
    details_json TEXT
);

CREATE INDEX idx_audit_logs_timestamp ON audit_logs (timestamp DESC);
CREATE INDEX idx_audit_logs_action ON audit_logs (action);
CREATE INDEX idx_audit_logs_actor ON audit_logs (actor_user_id);

-- FTS5 full-text search index with native Unicode diacritic folding (unicode61 remove_diacritics 2)
CREATE VIRTUAL TABLE audit_logs_fts USING fts5(
    action,
    actor_username,
    target_type,
    target_id,
    details_json,
    content='audit_logs',
    content_rowid='id',
    tokenize='unicode61 remove_diacritics 2'
);

CREATE TRIGGER trg_audit_logs_ai AFTER INSERT ON audit_logs BEGIN
    INSERT INTO audit_logs_fts (rowid, action, actor_username, target_type, target_id, details_json)
    VALUES (new.id, new.action, coalesce(new.actor_username, ''), coalesce(new.target_type, ''), coalesce(new.target_id, ''), coalesce(new.details_json, ''));
END;

CREATE TRIGGER trg_audit_logs_ad AFTER DELETE ON audit_logs BEGIN
    INSERT INTO audit_logs_fts (audit_logs_fts, rowid, action, actor_username, target_type, target_id, details_json)
    VALUES ('delete', old.id, old.action, coalesce(old.actor_username, ''), coalesce(old.target_type, ''), coalesce(old.target_id, ''), coalesce(old.details_json, ''));
END;

CREATE TABLE system_logs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp TEXT NOT NULL,
    level TEXT NOT NULL,
    logger TEXT NOT NULL,
    thread_name TEXT,
    message TEXT NOT NULL,
    exception TEXT
);

CREATE INDEX idx_system_logs_timestamp ON system_logs (timestamp DESC);
CREATE INDEX idx_system_logs_level ON system_logs (level);

CREATE TABLE task_history (
    id TEXT PRIMARY KEY,
    task_type TEXT NOT NULL,
    status TEXT NOT NULL,
    progress_percent INTEGER NOT NULL DEFAULT 0,
    message TEXT,
    error_details TEXT,
    options_json TEXT,
    triggered_by TEXT,
    started_at TEXT NOT NULL,
    finished_at TEXT
);

CREATE INDEX idx_task_history_started ON task_history (started_at DESC);

CREATE TABLE task_cron_configs (
    task_type TEXT PRIMARY KEY,
    cron_expression TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    last_run_at TEXT,
    last_status TEXT,
    updated_at TEXT NOT NULL
);
