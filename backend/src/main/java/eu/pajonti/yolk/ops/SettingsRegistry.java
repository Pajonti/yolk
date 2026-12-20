package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.jooq.tables.Settings;
import eu.pajonti.yolk.security.SecretCryptoService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Centralized typed settings registry (Bindery pattern):
 * single source of truth for keys, categories, defaults, bounds validation, public visibility and write-only AES-GCM secrets.
 */
@Service
public class SettingsRegistry {

    public enum SettingType {
        STRING, BOOLEAN, INTEGER, ENUM, SECRET
    }

    public record SettingDefinition(
            String key,
            String category,
            SettingType type,
            String defaultValue,
            String description,
            boolean publicVisible,
            Set<String> allowedValues,
            Integer minValue,
            Integer maxValue
    ) {}

    public record SettingItemView(
            String key,
            String category,
            SettingType type,
            String value,
            String defaultValue,
            String description,
            boolean secret,
            boolean hasValue,
            boolean publicVisible,
            Set<String> allowedValues,
            Integer minValue,
            Integer maxValue
    ) {}

    private static final String SECRET_MASK = "••••••••";

    private final Map<String, SettingDefinition> definitions = new LinkedHashMap<>();
    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;

    public SettingsRegistry(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        registerAll();
    }

    private void registerAll() {
        register("instance.name", "GENERAL", SettingType.STRING, "Yolk", "Display name shown in UI header and browser title", true, Set.of(), null, null);
        register("instance.default_locale", "GENERAL", SettingType.ENUM, "fr", "Default interface language", true, Set.of("fr", "en"), null, null);
        register("instance.guest_enabled", "GENERAL", SettingType.BOOLEAN, "false", "Enable read-only anonymous guest browsing", true, Set.of(), null, null);

        register("oidc.enabled", "AUTH_OIDC", SettingType.BOOLEAN, "false", "Enable OpenID Connect (OIDC) single sign-on", true, Set.of(), null, null);
        register("oidc.sso_only", "AUTH_OIDC", SettingType.BOOLEAN, "false", "Disable local password login when OIDC is enabled (override with YOLK_FORCE_DISABLE_OIDC=true)", true, Set.of(), null, null);
        register("oidc.button_label", "AUTH_OIDC", SettingType.STRING, "Se connecter avec SSO", "Label displayed on the OIDC login button", true, Set.of(), null, null);
        register("oidc.issuer_url", "AUTH_OIDC", SettingType.STRING, "", "OIDC provider issuer URL (used for /.well-known/openid-configuration)", false, Set.of(), null, null);
        register("oidc.client_id", "AUTH_OIDC", SettingType.STRING, "", "OIDC client identifier", false, Set.of(), null, null);
        register("oidc.client_secret", "AUTH_OIDC", SettingType.SECRET, "", "OIDC client secret (stored encrypted AES-256-GCM, write-only)", false, Set.of(), null, null);
        register("oidc.scopes", "AUTH_OIDC", SettingType.STRING, "openid profile email groups", "Space-separated OIDC scopes", false, Set.of(), null, null);
        register("oidc.auto_provision", "AUTH_OIDC", SettingType.BOOLEAN, "true", "Automatically create local accounts on first OIDC login", false, Set.of(), null, null);
        register("oidc.admin_group", "AUTH_OIDC", SettingType.STRING, "", "OIDC group name granting ADMIN privileges", false, Set.of(), null, null);
        register("oidc.group_claim", "AUTH_OIDC", SettingType.STRING, "groups", "JWT claim containing OIDC group memberships", false, Set.of(), null, null);

        register("storage.default_policy", "STORAGE", SettingType.ENUM, "SAFE_COPY_ON_WRITE", "Default file write policy protecting BitTorrent hardlinks (ADR-03)", false,
                Set.of("SAFE_COPY_ON_WRITE", "READ_ONLY", "IN_PLACE"), null, null);
        register("storage.network_polling_seconds", "STORAGE", SettingType.INTEGER, "5", "Polling interval in seconds when YOLK_STORAGE_MODE=NETWORK", false, Set.of(), 2, 300);

        register("drop.mode", "DROP", SettingType.ENUM, "REVIEW", "Yolk Drop ingest mode (REVIEW interactive queue vs AUTO_INGEST direct)", false,
                Set.of("REVIEW", "AUTO_INGEST"), null, null);
        register("drop.default_library_id", "DROP", SettingType.STRING, "", "Default target library ID for Yolk Drop auto-ingest and finalization", false, Set.of(), null, null);
        register("drop.duplicate_policy", "DROP", SettingType.ENUM, "IGNORE", "How Yolk Drop handles duplicate files already in target library", false,
                Set.of("IGNORE", "OVERWRITE", "NEW_RECORD"), null, null);
        register("drop.auto_enrich", "DROP", SettingType.BOOLEAN, "false", "Automatically run online metadata lookup on newly dropped files", false, Set.of(), null, null);
        register("drop.delete_source_after_ingest", "DROP", SettingType.BOOLEAN, "true", "Remove source file from /ingest after successful placement into library", false, Set.of(), null, null);

        register("metadata.enabled_providers", "METADATA", SettingType.STRING, "openlibrary,google,hardcover,bnf,dnb,audible,audnexus,comicvine",
                "Comma-separated list of enabled built-in metadata providers", false, Set.of(), null, null);
        register("metadata.apply_mode", "METADATA", SettingType.ENUM, "SMART", "Default metadata merge mode when applying provider matches", false,
                Set.of("REPLACE_MISSING", "REPLACE_ALL", "REPLACE_WHEN_PROVIDED", "SMART"), null, null);
        register("metadata.smart_confidence_threshold", "METADATA", SettingType.STRING, "0.85", "Minimum confidence score for SMART metadata overwrite", false, Set.of(), null, null);
        register("metadata.priority_matrix_json", "METADATA", SettingType.STRING,
                "{\"title\":[\"hardcover\",\"bnf\",\"openlibrary\",\"google\"],\"description\":[\"hardcover\",\"google\",\"bnf\",\"openlibrary\"],\"series\":[\"hardcover\",\"audible\",\"openlibrary\",\"bnf\"],\"cover\":[\"hardcover\",\"audible\",\"openlibrary\",\"google\"],\"authors\":[\"bnf\",\"hardcover\",\"openlibrary\",\"google\"]}",
                "JSON field-by-field provider priority matrix (p1->p4)", false, Set.of(), null, null);
        register("metadata.google_api_key", "METADATA", SettingType.SECRET, "", "Optional Google Books API key (encrypted AES-256-GCM)", false, Set.of(), null, null);
        register("metadata.hardcover_api_token", "METADATA", SettingType.SECRET, "", "Optional Hardcover.app GraphQL API token (encrypted AES-256-GCM)", false, Set.of(), null, null);
        register("metadata.comicvine_api_key", "METADATA", SettingType.SECRET, "", "Optional ComicVine API key (encrypted AES-256-GCM)", false, Set.of(), null, null);
        register("metadata.audible_region", "METADATA", SettingType.ENUM, "fr", "Default Audible catalog region", false,
                Set.of("com", "fr", "co.uk", "de", "ca", "com.au", "it", "es", "co.jp", "in"), null, null);

        register("acquisition.enabled", "ACQUISITION", SettingType.BOOLEAN, "true", "Enable *arr acquisition module (indexers, download clients, calendar, requests)", true, Set.of(), null, null);
        register("acquisition.auto_grab_enabled", "ACQUISITION", SettingType.BOOLEAN, "false", "Allow automated grabs from monitored authors and series", false, Set.of(), null, null);
        register("acquisition.placement_mode", "ACQUISITION", SettingType.ENUM, "auto", "How completed downloads are placed into libraries (auto=hardlink torrent/move usenet)", false,
                Set.of("auto", "hardlink", "copy", "move", "external"), null, null);
        register("acquisition.external_drop_dir", "ACQUISITION", SettingType.STRING, "", "External drop folder path when placement_mode=external (e.g. Storyteller)", false, Set.of(), null, null);
        register("acquisition.pair_gating_enabled", "ACQUISITION", SettingType.BOOLEAN, "false", "Hold external placement until both Ebook and Audiobook slots are ready (Pair Gating)", false, Set.of(), null, null);
        register("acquisition.pair_gating_timeout_hours", "ACQUISITION", SettingType.INTEGER, "72", "Hours before releasing an importHeld Pair Gating download", false, Set.of(), 1, 720);
        register("acquisition.content_check_mode", "ACQUISITION", SettingType.ENUM, "warn", "Post-download embedded title/author validation mode (forced block on slskd & upgrades)", false,
                Set.of("off", "warn", "block"), null, null);
        register("acquisition.reject_words", "ACQUISITION", SettingType.STRING, "summary,study guide,coloring book,workbook,sample", "Comma-separated global words rejecting noisy releases", false, Set.of(), null, null);
        register("acquisition.stall_timeout_minutes", "ACQUISITION", SettingType.INTEGER, "120", "Minutes without progress before flagging a download as stalled", false, Set.of(), 10, 4320);
        register("acquisition.author_discovery_interval_hours", "ACQUISITION", SettingType.INTEGER, "24", "Interval in hours between monitored author new-release discovery runs", false, Set.of(), 1, 720);
        register("acquisition.search_wanted_interval_minutes", "ACQUISITION", SettingType.INTEGER, "60", "Interval in minutes between automated wanted searches", false, Set.of(), 5, 1440);

        register("requests.enabled", "REQUESTS", SettingType.BOOLEAN, "true", "Enable user book/author request workflow", true, Set.of(), null, null);
        register("requests.max_pending_per_user", "REQUESTS", SettingType.INTEGER, "25", "Maximum pending requests per requester user", false, Set.of(), 1, 500);
        register("requests.auto_approve_default", "REQUESTS", SettingType.BOOLEAN, "false", "Auto-approve user requests globally by default", false, Set.of(), null, null);
        register("requests.default_daily_auto_approve_limit", "REQUESTS", SettingType.INTEGER, "5", "Default UTC daily quota for auto-approved requests per user", false, Set.of(), 1, 200);

        register("notifications.max_retries", "NOTIFICATIONS", SettingType.INTEGER, "5", "Maximum delivery retry attempts for persistent SQLite outbox", false, Set.of(), 1, 20);
        register("notifications.auto_disable_after_failures", "NOTIFICATIONS", SettingType.INTEGER, "10", "Consecutive failures before automatically disabling a notification channel", false, Set.of(), 1, 100);

        register("smtp.host", "NOTIFICATIONS", SettingType.STRING, "", "SMTP server hostname for email notifications and Send-to-eReader", false, Set.of(), null, null);
        register("smtp.port", "NOTIFICATIONS", SettingType.INTEGER, "587", "SMTP server port (587 STARTTLS, 465 SSL, 25 plain)", false, Set.of(), 1, 65535);
        register("smtp.username", "NOTIFICATIONS", SettingType.STRING, "", "SMTP authentication username", false, Set.of(), null, null);
        register("smtp.password", "NOTIFICATIONS", SettingType.SECRET, "", "SMTP authentication password (encrypted AES-256-GCM)", false, Set.of(), null, null);
        register("smtp.from", "NOTIFICATIONS", SettingType.STRING, "yolk@localhost", "Sender From address for outgoing emails", false, Set.of(), null, null);
        register("smtp.starttls", "NOTIFICATIONS", SettingType.BOOLEAN, "true", "Enable STARTTLS encryption for SMTP", false, Set.of(), null, null);
        register("smtp.ssl", "NOTIFICATIONS", SettingType.BOOLEAN, "false", "Enable implicit SMTPS (TLS/SSL) encryption", false, Set.of(), null, null);

        register("audio.hls_segment_seconds", "AUDIO", SettingType.INTEGER, "6", "Duration in seconds of each FFmpeg HLS MPEG-TS segment", false, Set.of(), 2, 30);
        register("audio.transcode_bitrate_kbps", "AUDIO", SettingType.INTEGER, "128", "Default AAC bitrate (kbps) when HLS transcoding incompatible audio codecs", false, Set.of(), 32, 320);
        register("audio.max_concurrent_ffmpeg_jobs", "AUDIO", SettingType.INTEGER, "2", "Maximum concurrent FFmpeg transcoding/merge/embed jobs", false, Set.of(), 1, 8);
        register("audio.x_accel_prefix", "AUDIO", SettingType.STRING, "", "Optional reverse-proxy X-Accel-Redirect internal prefix for zero-copy Direct Play", false, Set.of(), null, null);

        register("podcasts.auto_download_enabled", "PODCASTS", SettingType.BOOLEAN, "true", "Enable scheduled automatic podcast episode downloads", false, Set.of(), null, null);
        register("podcasts.circuit_breaker_threshold", "PODCASTS", SettingType.INTEGER, "24", "Consecutive feed failures before disabling auto-download on a dead podcast feed", false, Set.of(), 3, 200);
        register("podcasts.default_max_new_episodes", "PODCASTS", SettingType.INTEGER, "3", "Default maximum new episodes downloaded per scheduled podcast sweep", false, Set.of(), 1, 50);
        register("podcasts.default_cron", "PODCASTS", SettingType.STRING, "0 0 * * *", "Default 5-field cron schedule for automatic podcast checks", false, Set.of(), null, null);
        register("podcasts.default_max_episodes_to_keep", "PODCASTS", SettingType.INTEGER, "0", "Default rolling retention cap per podcast (0 = unlimited)", false, Set.of(), 0, 500);

        register("abs.adapter_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable Audiobookshelf-compatible REST adapter under /abs (Plappa, ShelfPlayer, Lissen, AudioBooth)", true, Set.of(), null, null);
        register("kobo.sync_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable Kobo Sync server under /api/kobo/{token}/v1", true, Set.of(), null, null);
        register("kobo.store_proxy_url", "PROTOCOLS", SettingType.STRING, "https://storeapi.kobo.com", "Upstream Kobo Store API base URL when store proxy mode is enabled", false, Set.of(), null, null);
        register("koreader.sync_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable KOReader Sync server under /api/koreader", true, Set.of(), null, null);
        register("opds.enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable OPDS 1.2 & OpenSearch catalog server under /opds", true, Set.of(), null, null);
        register("opds.page_size", "PROTOCOLS", SettingType.INTEGER, "40", "Default page size for OPDS Atom feeds", false, Set.of(), 10, 200);
        register("komga.enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable Komga-compatible API under /komga/api/v1 (Mihon, Tachiyomi, Komelia)", true, Set.of(), null, null);
        register("email.allow_adhoc_recipient", "PROTOCOLS", SettingType.BOOLEAN, "true", "Allow users with CAN_SEND_EMAIL to send to ad-hoc e-reader addresses", false, Set.of(), null, null);
        register("email.auto_convert_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Automatically convert incompatible ebook formats via Calibre CLI before emailing to e-readers", false, Set.of(), null, null);
        register("shares.public_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable public share links under /share/{slug}", true, Set.of(), null, null);
        register("rss.open_feeds_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable Open Podcasting 2.0 RSS feeds under /feed/{slug}", true, Set.of(), null, null);
        register("hardcover.api_url", "PROTOCOLS", SettingType.STRING, "https://api.hardcover.app/v1/graphql", "Hardcover.app GraphQL API endpoint for progress and annotation sync", false, Set.of(), null, null);
        register("eink.lite_enabled", "PROTOCOLS", SettingType.BOOLEAN, "true", "Enable E-Ink lightweight HTML interface under /lite and QR remote login", true, Set.of(), null, null);

        register("backup.enabled", "BACKUP", SettingType.BOOLEAN, "true", "Enable scheduled online SQLite VACUUM INTO backups", false, Set.of(), null, null);
        register("backup.retention_count", "BACKUP", SettingType.INTEGER, "7", "Number of scheduled backup files retained before pruning", false, Set.of(), 1, 100);
        register("backup.cron", "BACKUP", SettingType.STRING, "0 0 3 * * *", "6-field Spring cron expression for scheduled backups", false, Set.of(), null, null);

        register("logs.retention_days", "OBSERVABILITY", SettingType.INTEGER, "14", "Days to retain persisted SQLite system logs", false, Set.of(), 1, 365);

        register("convert.enabled", "PIPELINES", SettingType.BOOLEAN, "true", "Enable Calibre CLI conversions, polish and CBR-to-CBZ pipelines", true, Set.of(), null, null);
        register("convert.calibre_bin", "PIPELINES", SettingType.STRING, "ebook-convert", "Calibre ebook-convert executable path", false, Set.of(), null, null);
        register("convert.polish_bin", "PIPELINES", SettingType.STRING, "ebook-polish", "Calibre ebook-polish executable path", false, Set.of(), null, null);
        register("convert.max_concurrent", "PIPELINES", SettingType.INTEGER, "2", "Maximum concurrent Calibre/Archive conversion jobs", false, Set.of(), 1, 8);
        register("convert.auto_convert_enabled", "PIPELINES", SettingType.BOOLEAN, "false", "Automatically queue conversion on newly ingested legacy ebook formats", false, Set.of(), null, null);
        register("convert.auto_convert_source_formats", "PIPELINES", SettingType.STRING, "MOBI,AZW3,AZW,FB2,LIT,RTF", "Comma-separated source formats eligible for auto-conversion on ingest", false, Set.of(), null, null);
        register("convert.auto_convert_target_format", "PIPELINES", SettingType.ENUM, "EPUB", "Target format for auto-conversion on ingest", false,
                Set.of("EPUB", "KEPUB", "AZW3", "MOBI", "PDF"), null, null);
        register("convert.keep_backup", "PIPELINES", SettingType.BOOLEAN, "true", "Keep .bak backups before modifying or polishing ebook files", false, Set.of(), null, null);

        register("fixer.auto_fix_on_ingest", "PIPELINES", SettingType.BOOLEAN, "false", "Automatically run Kindle EPUB Fixer 2.0 on newly ingested EPUB files", false, Set.of(), null, null);
        register("fixer.strip_embedded_fonts", "PIPELINES", SettingType.BOOLEAN, "false", "Strip embedded font files when running Kindle EPUB Fixer 2.0", false, Set.of(), null, null);
        register("fixer.remove_javascript", "PIPELINES", SettingType.BOOLEAN, "true", "Strip JavaScript tags and scripts when running Kindle EPUB Fixer 2.0", false, Set.of(), null, null);
        register("fixer.strip_amazon_identifiers", "PIPELINES", SettingType.BOOLEAN, "false", "Strip Amazon ASIN/MOBI identifiers when running Kindle EPUB Fixer 2.0", false, Set.of(), null, null);

        register("organize.default_template", "PIPELINES", SettingType.STRING, "{Author}/{Series}/{SeriesNumber:2} - {Title}{ ({Year}) }", "Default disk file naming template for library reorganization", false, Set.of(), null, null);
        register("organize.max_filename_bytes", "PIPELINES", SettingType.INTEGER, "214", "Maximum UTF-8 byte length per path segment during disk reorganization", false, Set.of(), 64, 240);
        register("organize.flatten_multi_disc", "PIPELINES", SettingType.BOOLEAN, "false", "Flatten Disc 1/Disc 2 multi-disc audiobook directories during reorganization", false, Set.of(), null, null);

        register("duplicates.format_priority", "DUPLICATES", SettingType.STRING, "KEPUB,EPUB,AZW3,MOBI,PDF,CBZ,CBR,CB7,M4B,OPUS,MP3,FLAC", "Format priority order for highest_quality_format duplicate resolution strategy", false, Set.of(), null, null);
        register("duplicates.auto_backup", "DUPLICATES", SettingType.BOOLEAN, "true", "Automatically back up files to /config/backups/duplicates before deleting duplicates", false, Set.of(), null, null);
        register("duplicates.min_free_disk_mb", "DUPLICATES", SettingType.INTEGER, "512", "Minimum required free disk space in MiB before backing up and resolving duplicates", false, Set.of(), 64, 1048576);

        register("covers.smart_crop_enabled", "METADATA", SettingType.BOOLEAN, "true", "Automatically crop solid letterbox borders on cover images (webtoon/scans)", false, Set.of(), null, null);

        register("geoip.enabled", "OBSERVABILITY", SettingType.BOOLEAN, "false", "Enable opt-in GeoIP country lookup on audit log entries (disabled by default)", false, Set.of(), null, null);
        register("geoip.local_db_path", "OBSERVABILITY", SettingType.STRING, "/config/geoip/dbip-country-lite.csv", "Path to optional local IPv4 CIDR country CSV file (DB-IP Lite format)", false, Set.of(), null, null);
        register("geoip.remote_url_template", "OBSERVABILITY", SettingType.STRING, "", "Optional HTTPS GeoIP JSON endpoint template with {ip} placeholder (SsrfGuard STRICT)", false, Set.of(), null, null);
    }

    private void register(String key, String category, SettingType type, String defaultValue, String description,
                          boolean publicVisible, Set<String> allowedValues, Integer minValue, Integer maxValue) {
        definitions.put(key, new SettingDefinition(key, category, type, defaultValue, description, publicVisible, allowedValues, minValue, maxValue));
    }

    public List<SettingItemView> listAll(String query) {
        Map<String, String> stored = loadStoredMap();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return definitions.values().stream()
                .filter(d -> needle.isEmpty()
                        || d.key().toLowerCase(Locale.ROOT).contains(needle)
                        || d.category().toLowerCase(Locale.ROOT).contains(needle)
                        || d.description().toLowerCase(Locale.ROOT).contains(needle))
                .map(d -> toView(d, stored.get(d.key())))
                .toList();
    }

    public Map<String, Object> publicSettings() {
        Map<String, String> stored = loadStoredMap();
        Map<String, Object> result = new LinkedHashMap<>();
        for (SettingDefinition def : definitions.values()) {
            if (!def.publicVisible()) {
                continue;
            }
            String raw = stored.getOrDefault(def.key(), def.defaultValue());
            result.put(def.key(), parseTypedValue(def, raw));
        }
        return result;
    }

    public String getString(String key) {
        SettingDefinition def = definitions.get(key);
        if (def == null) {
            throw new IllegalArgumentException("Unknown setting key: " + key);
        }
        String raw = readDsl.select(Settings.SETTINGS.VALUE)
                .from(Settings.SETTINGS)
                .where(Settings.SETTINGS.KEY.eq(key))
                .fetchOneInto(String.class);
        if (raw == null) {
            return def.defaultValue();
        }
        return def.type() == SettingType.SECRET ? crypto.decrypt(raw) : raw;
    }

    public boolean getBoolean(String key) {
        return Boolean.parseBoolean(getString(key));
    }

    public int getInt(String key) {
        return Integer.parseInt(getString(key));
    }

    @Transactional
    public List<SettingItemView> updateBatch(Map<String, String> updates, String updatedBy) {
        if (updates == null || updates.isEmpty()) {
            return listAll(null);
        }
        String now = Instant.now().toString();
        for (Map.Entry<String, String> entry : updates.entrySet()) {
            String key = entry.getKey();
            SettingDefinition def = definitions.get(key);
            if (def == null) {
                throw new IllegalArgumentException("Unknown setting key: " + key);
            }
            String rawVal = entry.getValue() == null ? "" : entry.getValue().trim();
            // Do not overwrite secret when client sends back the masked placeholder
            if (def.type() == SettingType.SECRET && SECRET_MASK.equals(rawVal)) {
                continue;
            }
            validateValue(def, rawVal);
            String toPersist = (def.type() == SettingType.SECRET && !rawVal.isEmpty())
                    ? crypto.encrypt(rawVal)
                    : rawVal;

            writeDsl.insertInto(Settings.SETTINGS)
                    .set(Settings.SETTINGS.KEY, key)
                    .set(Settings.SETTINGS.VALUE, toPersist)
                    .set(Settings.SETTINGS.IS_SECRET, def.type() == SettingType.SECRET ? 1 : 0)
                    .set(Settings.SETTINGS.UPDATED_AT, now)
                    .set(Settings.SETTINGS.UPDATED_BY, updatedBy)
                    .onConflict(Settings.SETTINGS.KEY)
                    .doUpdate()
                    .set(Settings.SETTINGS.VALUE, toPersist)
                    .set(Settings.SETTINGS.IS_SECRET, def.type() == SettingType.SECRET ? 1 : 0)
                    .set(Settings.SETTINGS.UPDATED_AT, now)
                    .set(Settings.SETTINGS.UPDATED_BY, updatedBy)
                    .execute();
        }
        Map<String, String> stored = writeDsl.selectFrom(Settings.SETTINGS)
                .fetchMap(Settings.SETTINGS.KEY, Settings.SETTINGS.VALUE);
        return definitions.values().stream()
                .map(d -> toView(d, stored.get(d.key())))
                .toList();
    }

    @Transactional
    public void resetCategory(String category) {
        List<String> keys = definitions.values().stream()
                .filter(d -> category == null || category.isBlank() || d.category().equalsIgnoreCase(category.trim()))
                .map(SettingDefinition::key)
                .toList();
        if (!keys.isEmpty()) {
            writeDsl.deleteFrom(Settings.SETTINGS)
                    .where(Settings.SETTINGS.KEY.in(keys))
                    .execute();
        }
    }

    private void validateValue(SettingDefinition def, String val) {
        switch (def.type()) {
            case BOOLEAN -> {
                if (!val.equalsIgnoreCase("true") && !val.equalsIgnoreCase("false")) {
                    throw new IllegalArgumentException("Setting " + def.key() + " must be 'true' or 'false'");
                }
            }
            case INTEGER -> {
                int parsed;
                try {
                    parsed = Integer.parseInt(val);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Setting " + def.key() + " must be an integer");
                }
                if (def.minValue() != null && parsed < def.minValue()) {
                    throw new IllegalArgumentException("Setting " + def.key() + " must be >= " + def.minValue());
                }
                if (def.maxValue() != null && parsed > def.maxValue()) {
                    throw new IllegalArgumentException("Setting " + def.key() + " must be <= " + def.maxValue());
                }
            }
            case ENUM -> {
                if (!def.allowedValues().contains(val)) {
                    throw new IllegalArgumentException("Setting " + def.key() + " must be one of " + def.allowedValues());
                }
            }
            case STRING, SECRET -> {
                if (val.length() > 4096) {
                    throw new IllegalArgumentException("Setting " + def.key() + " exceeds maximum length");
                }
            }
        }
    }

    private Map<String, String> loadStoredMap() {
        return readDsl.selectFrom(Settings.SETTINGS)
                .fetchMap(Settings.SETTINGS.KEY, Settings.SETTINGS.VALUE);
    }

    private SettingItemView toView(SettingDefinition def, String storedRaw) {
        boolean isSecret = def.type() == SettingType.SECRET;
        boolean hasValue = storedRaw != null && !storedRaw.isBlank();
        String displayedValue = isSecret
                ? (hasValue ? SECRET_MASK : "")
                : (storedRaw != null ? storedRaw : def.defaultValue());
        return new SettingItemView(
                def.key(),
                def.category(),
                def.type(),
                displayedValue,
                isSecret ? "" : def.defaultValue(),
                def.description(),
                isSecret,
                hasValue,
                def.publicVisible(),
                def.allowedValues(),
                def.minValue(),
                def.maxValue()
        );
    }

    private Object parseTypedValue(SettingDefinition def, String raw) {
        return switch (def.type()) {
            case BOOLEAN -> Boolean.parseBoolean(raw);
            case INTEGER -> Integer.parseInt(raw);
            default -> raw;
        };
    }
}
