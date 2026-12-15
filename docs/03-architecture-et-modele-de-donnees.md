# 03 — Architecture Technique Cible & Modèle de Données Unifié

> Ce document traduit la spécification fonctionnelle ([02-specifications-fonctionnelles.md](02-specifications-fonctionnelles.md)) en architecture logicielle et matérielle adaptée aux contraintes retenues pour **Yolk** :
> - **Déploiement** : Image Docker unique (~780 Mo, Debian/Ubuntu glibc, Calibre CLI + FFmpeg + Kepubify + PDFium + libarchive embarqués, zéro BDD externe)
> - **Backend / BFF** : **Java 25** + **Spring Boot 4** + **Maven** (packages métier clairs, **sans Spring Modulith** / Virtual Threads / ShenandoahGC)
> - **Frontend** : **Vue.js 3** (TypeScript, `npm`/Vite, SPA servie par le BFF, mode léger e-ink)
> - **Base de données** : **SQLite embarqué** (fichier unique `/config/yolk.db`, mode WAL, double pool HikariCP, **Flyway + jOOQ OSS**, FTS5)
> - **Licence** : **Apache-2.0 / MIT clean-room** (zéro dépendance copyleft liée, outils externes isolés en CLI)

---

## 1. Architecture Globale (Image Docker Unique)

```mermaid
flowchart TB
    subgraph Clients["Clients & Écosystème Externe"]
        WEB["Navigateur Desktop / Mobile / PWA (Vue 3)"]
        EINK["Navigateur E-Ink (Mode Léger + QR Login)"]
        KOBO["Liseuse Kobo (Kobo Sync API)"]
        KOREADER["KOReader (KOSync API)"]
        OPDS_C["Apps OPDS / Komga (Mihon, Moon+, Komelia)"]
        POD_C["Apps Podcasts (Open RSS /feed/:slug)"]
        MOB["Apps Mobiles (API Yolk / Adaptateur REST /abs)"]
    end

    subgraph Container["Conteneur Docker Unique Yolk (Debian/Ubuntu Slim + Temurin JRE 25)"]
        subgraph BFF["Spring Boot 4 BFF — Java 25 / Maven (Virtual Threads)"]
            SEC["Chaînes de Sécurité Multi-Protocoles (BFF Cookie+CSRF, OIDC PKCE, ForwardAuth, Basic OPDS/Komga, Kobo Token, KOSync, ABS JWT, API Keys)"]
            STATIC["Serveur SPA Vue 3 + Assets Statiques + Iframe COOP/COEP PDFium"]
            API_BFF["Contrôleurs BFF (/api/v1/*) & OpenAPI Scalar"]
            API_PROTO["Adaptateurs Protocoles (/api/kobo, /api/koreader, /opds, /komga, /abs, /feed, /share)"]
            WS["Temps Réel (WebSocket Spring + SSE)"]

            subgraph Core["Packages Métier (Sans Spring Modulith)"]
                M_CAT["Catalogue, Bibliothèques, Magic Shelves & Recherche FTS5"]
                M_ING["Watcher Hybride, Scanner, Yolk Drop & Migrations"]
                M_MED["Metadata Aggregator (20+ Providers & Custom OpenAPI)"]
                M_READ["Streaming EPUB/CBX/PDF & Pont Position Triple"]
                M_AUD["Streaming Audio Direct/HLS, Outils M4B & Podcasts"]
                M_ACQ["Moteur Acquisition *arr (Indexeurs, Clients, FSM, Requêtes)"]
                M_USR["Auth, RBAC, Restrictions, Stats, Notebook & Audit"]
                M_OPS["Scheduler Persistant, Outbox Notifications, Backup & Santé"]
            end
        end

        subgraph Native["Binaires & Bibliothèques Natives Embarquées (CLI / Natif)"]
            FFMPEG["ffmpeg & ffprobe (HLS, M4B, Embed Tags, Probing, Covers)"]
            KEPUB["kepubify (EPUB vers KEPUB)"]
            PDFIUM["pdfium4j (Rendu PDF, XMP, Komga PDF)"]
            LIBARC["libarchive / 7zz (CBZ, CBR, CB7 — sans junrar)"]
            CALIBRE["Calibre CLI Embarqué (ebook-convert, ebook-polish, plugins /config/calibre/plugins)"]
        end

        subgraph Storage["Volumes Montés"]
            V_CFG["/config (yolk.db local WAL, covers/, fonts/, icons/, backups/, cache/)"]
            V_ING["/ingest (Yolk Drop / Auto-Ingest)"]
            V_LIB["/libraries (Ebooks, Comics, Audiobooks, Podcasts — Local ou NAS)"]
            V_DL["/downloads (Partagé avec clients Torrent/Usenet pour Hardlinks)"]
        end
    end

    WEB --> SEC
    EINK --> SEC
    KOBO --> SEC
    KOREADER --> SEC
    OPDS_C --> SEC
    POD_C --> SEC
    MOB --> SEC

    SEC --> STATIC
    SEC --> API_BFF
    SEC --> API_PROTO
    SEC --> WS

    API_BFF --> Core
    API_PROTO --> Core
    WS --> Core

    M_AUD --> FFMPEG
    M_READ --> KEPUB
    M_READ --> PDFIUM
    M_READ --> LIBARC
    M_ING --> CALIBRE

    Core --> V_CFG
    M_ING --> V_ING
    M_CAT --> V_LIB
    M_ACQ --> V_DL
```

### Principes Structurants & Organisation Monorepo (ADR-13)
1. **Monorepo propre à 2 dossiers racines (sans Spring Modulith)** :
   - `backend/` : projet **Maven** (`groupId: eu.pajonti.yolk`) Java 25 / Spring Boot 4 structuré en packages métier lisibles (`catalog`, `ingestion`, `metadata`, `readers`, `audio`, `podcasts`, `acquisition`, `protocols`, `security`, `ops`, `shared`), avec `flyway-maven-plugin` + `jooq-codegen-maven` en phase `generate-sources`, et un profil optionnel `-Pbundle-frontend` (`frontend-maven-plugin`) pour empaqueter hors Docker.
   - `frontend/` : projet **`npm` + Vite + Vue 3 + TypeScript** (HMR local sur `:5173` proxifié vers `:8080`, types API générés depuis OpenAPI via `openapi-typescript`).
   - `Dockerfile` multi-stage à la racine empaquetant le build `frontend/dist/` dans `classpath:/static/` du Fat JAR Maven.
2. **Séparation stricte `/config` (local) vs `/libraries` (local ou NAS)** : la base SQLite `/config/yolk.db` **doit toujours résider sur un système de fichiers local** (pour garantir le verrouillage POSIX WAL sans corruption), tandis que `/libraries`, `/ingest` et `/downloads` peuvent être montés en NFS/SMB (mode `YOLK_STORAGE_MODE=NETWORK` activant automatiquement le polling + webhook watcher).
3. **Zero-Copy & Flux Réactifs** :
   - Audio Direct Play & téléchargements : `FileChannel.transferTo` (HTTP Byte-Range RFC 7233, `ETag`) + option `X-Accel-Redirect`.
   - EPUB Web : streaming ressource par ressource (`/api/v1/reader/epub/{fileId}/file/{*path}`) sans téléchargement de l'archive complète.
   - Audiobooks multi-pistes en téléchargement : flux `ZipOutputStream` en mode `STORED` (non compressé, zéro fichier temporaire).
   - Recherche métadonnées / couvertures / logs live : streaming **SSE (`SseEmitter` / `Flux`)** sur Virtual Threads.

---

## 2. Ingénierie Java 25, Spring Boot 4 & SQLite Haute Concurrence

L'analyse croisée de **Grimmory** (Java 25 + Spring Boot 4), **Bindery** (SQLite double-pool WAL + `VACUUM INTO`) et **Audiobookshelf** (SQLite `BEGIN IMMEDIATE` + `unaccent`) permet d'éviter d'emblée les pièges classiques de SQLite sous JVM.

### 2.1 Tuning JVM Java 25 pour Conteneur Auto-Hébergé
Inspiré directement des réglages de production éprouvés de Grimmory (`Dockerfile`) :
```text
--enable-native-access=ALL-UNNAMED
-XX:+UseShenandoahGC
-XX:ShenandoahGCHeuristics=compact
-XX:ShenandoahUncommitDelay=5000
-XX:ShenandoahGuaranteedGCInterval=30000
-XX:+UseCompactObjectHeaders
-XX:+UseStringDeduplication
-XX:InitialRAMPercentage=8.0
-XX:MaxRAMPercentage=60.0
-XX:MaxMetaspaceSize=256m
-XX:MaxDirectMemorySize=256m
-XX:+ExitOnOutOfMemoryError
```
- **Virtual Threads (`spring.threads.virtual.enabled=true`)** : gèrent des centaines de connexions simultanées (streaming audio/EPUB, SSE métadonnées, WebSockets, polling clients *arr) avec une empreinte mémoire minime.
- **Pools d'exécution dédiés** :
  - `scanAndIngestExecutor` : sérialisé (`1` thread) pour éviter la contention disque et SQLite.
  - `mediaToolsExecutor` : concurrence bornée (`1` à `2` processus `ffmpeg`/`ebook-convert` simultanés pour protéger le CPU/RAM du NAS).
  - `argon2Semaphore` : sémaphore global de `2` à `4` permis plafonnant la mémoire KDF pic à 256 MiB contre les rafales de connexions.

### 2.2 Architecture SQLite Double-Pool & Couche d'Accès Données

> **Point architectural critique (voir [ADR-05](04-decisions-architecture-et-arbitrages.md#adr-05))** : SQLite autorise **un seul écrivain simultané** et **N lecteurs parallèles** en mode WAL. Un pool HikariCP unique partagé avec Hibernate/JPA conduit presque systématiquement à des erreurs `SQLITE_BUSY` dès qu'un scan de bibliothèque ou un poll de téléchargement s'exécute en parallèle de la navigation UI.

**Design retenu pour Yolk** :
1. **Driver JDBC** : `org.xerial:sqlite-jdbc` (SQLite 3.47+ compilé avec **FTS5**, **JSON1**, **RTREE**, **Window Functions** inclus nativement).
2. **Deux DataSources HikariCP distinctes sur `/config/yolk.db`** (droits fichier `0600`) :
   - **`writeDataSource`** (`maximumPoolSize = 1`, `autoCommit = false`) :
     - Pragmas d'initialisation de connexion :
       `PRAGMA journal_mode = WAL;`
       `PRAGMA synchronous = NORMAL;`
       `PRAGMA busy_timeout = 5000;`
       `PRAGMA foreign_keys = ON;`
       `PRAGMA temp_store = MEMORY;`
       `PRAGMA cache_size = -32000;` *(32 Mo, configurable via env)*
     - Transactions démarrées en **`BEGIN IMMEDIATE`** (acquiert le verrou d'écriture au début de la transaction, éliminant les deadlocks d'escalade `READ → WRITE`).
   - **`readDataSource`** (`maximumPoolSize = 6`, `readOnly = true`) :
     - Pragmas d'initialisation : `PRAGMA query_only = ON; PRAGMA busy_timeout = 5000; PRAGMA foreign_keys = ON; PRAGMA mmap_size = 268435456;` (configurable).
     - Utilisé par toutes les lectures (`@Transactional(readOnly = true)` ou DSL jOOQ `readDsl`), garantissant que les scans, imports ou polls ne bloquent jamais le catalogue, les lecteurs ni les sondes de santé.
   - **Connexion de sauvegarde isolée (`VACUUM INTO`)** : ouverte directement hors HikariCP en mode `open_mode=READONLY` pour exécuter `VACUUM INTO '<backup>.tmp'` sans bloquer ni `writeDataSource` ni `readDataSource`.
3. **Couche SQL retenue : Maven + Flyway + jOOQ (OSS Apache-2.0) + Spring `JdbcClient`** (validé — [ADR-05](04-decisions-architecture-et-arbitrages.md#adr-05)) :
   - Au build Maven (`mvn generate-sources`), `flyway-maven-plugin` applique les migrations SQL sur une base SQLite temporaire dans `target/`, puis `jooq-codegen-maven` génère le DSL Java type-safe en ~1 seconde.
   - Supporte nativement toutes les forces de SQLite : **FTS5** (`MATCH`, `bm25()`), fonctions **JSON** (`json_each()`, `json_extract()`), **Window Functions** (`LAG()`, `LEAD()`, `PARTITION BY` pour Reading DNA et durées de session), **CTEs récursives**, **Keyset pagination** et compilation dynamique sûre des **Magic Shelves** (60+ champs × 20 opérateurs) sans les contorsions d'un dialecte Hibernate SQLite communautaire non officiel.
4. **Migrations & Sécurité DB** :
   - **Flyway** (`flyway-core`) avec **sauvegarde automatique préalable** `yolk.db.pre-migration.bak` avant chaque montée de version.
   - **Restauration à froid `.restore-pending`** : avant l'initialisation des pools Spring (`ApplicationContextInitializer`), si `/config/yolk.db.restore-pending` existe, Yolk vérifie `PRAGMA integrity_check`, archive l'ancienne DB, supprime `-wal`/`-shm` et remplace atomiquement `yolk.db`.
   - **Vérification d'intégrité (`db-check` / `db-repair`)** : `PRAGMA foreign_key_check` + `PRAGMA integrity_check` en CLI et dans l'UI Admin.
5. **Recherche Full-Text & Diacritiques sans extension C tierce** :
   - Tables virtuelles **FTS5** configurées avec `tokenize = 'unicode61 remove_diacritics 2'` (insensible aux accents et à la casse pour toutes les langues latines/européennes, remplaçant `libnusqlite3` sans binaire C fragile), maintenues à jour par triggers SQLite + tâche de reconstruction d'index.

---

## 3. Modèle de Données Unifié (SQLite)

### 3.1 Diagramme Entité-Relation Global (ERD)

```mermaid
erDiagram
    LIBRARIES ||--o{ LIBRARY_ROOTS : "contient"
    LIBRARIES ||--o{ WORKS : "heberge"
    LIBRARIES ||--o{ PODCASTS : "heberge"

    WORKS ||--o{ EDITIONS : "possede 1..N"
    WORKS ||--o{ MEDIA_FILES : "possede 0..N"
    WORKS ||--o| COMIC_METADATA : "etend 0..1"
    WORKS ||--o{ WORK_IDENTIFIERS : "mappe"
    WORKS ||--o{ WORK_SERIES : "appartient"
    WORKS ||--o{ WORK_CONTRIBUTORS : "associe"
    WORKS ||--o{ WORK_TAXONOMIES : "classe"
    WORKS ||--o{ WORK_CUSTOM_VALUES : "etend"
    WORKS ||--o{ PUBLIC_REVIEWS : "recoit"

    MEDIA_FILES ||--o{ FILE_CHECKSUMS : "historise partialMD5"
    MEDIA_FILES ||--o{ KOBO_SPAN_MAPS : "indexe"

    SERIES ||--o{ WORK_SERIES : "ordonne"
    SERIES ||--o| SERIES_MONITORING : "surveille"
    CONTRIBUTORS ||--o{ WORK_CONTRIBUTORS : "participe"
    CONTRIBUTORS ||--o{ CONTRIBUTOR_ALIASES : "alias"
    CONTRIBUTORS ||--o{ CONTRIBUTOR_IDENTIFIERS : "identifiants"

    PODCASTS ||--o{ PODCAST_EPISODES : "contient"

    USERS ||--o{ USER_SESSIONS : "sessions"
    USERS ||--o{ USER_PERMISSIONS : "droits"
    USERS ||--o{ CONTENT_RESTRICTIONS : "restrictions"
    USERS ||--o{ SHELVES : "cree"
    USERS ||--o{ MAGIC_SHELVES : "definit"
    USERS ||--o{ PLAYLISTS : "compose"
    USERS ||--o{ USER_WORK_PROGRESS : "suit"
    USERS ||--o{ USER_FILE_PROGRESS : "suit fichier"
    USERS ||--o{ CONSUMPTION_SESSIONS : "enregistre"
    USERS ||--o{ NOTEBOOK_ENTRIES : "annote"
    USERS ||--o{ READING_GOALS : "vise"
    USERS ||--o{ REQUESTS : "demande"

    SHELVES ||--o{ SHELF_ITEMS : "ordonne"
    PLAYLISTS ||--o{ PLAYLIST_ITEMS : "enchaîne"

    WORKS ||--o{ DOWNLOADS : "acquiert"
    INDEXERS ||--o{ DOWNLOADS : "fournit"
    DOWNLOAD_CLIENTS ||--o{ DOWNLOADS : "telecharge"
    WORKS ||--o{ BLOCKLIST : "bloque"
    WORKS ||--o{ REQUESTS : "cible"
```

### 3.2 Catalogue Détaillé des Tables Unifiées (67 Tables Cibles)

#### A. Bibliothèques, Stockage & Catalogue Central (16 tables)
| Table | Colonnes clés | Rôle & Origine |
|---|---|---|
| `libraries` | `id`, `name`, `media_type` (`BOOK`/`COMIC`/`AUDIOBOOK`/`PODCAST`/`MIXED`), `organization_mode` (`BOOK_PER_FILE`/`BOOK_PER_FOLDER`), `storage_policy` (`READ_ONLY`/`SAFE_COW`/`IN_PLACE`), `icon`, `icon_type`, `display_order`, `cover_aspect_ratio`, `watch_enabled`, `auto_scan_cron`, `file_naming_pattern`, `allowed_formats_json`, `format_priority_json`, `metadata_precedence_json`, `metadata_provider_overrides_json`, `settings_json`, `last_scan_at` | Fusion Grimmory + ABS + Bindery `root_folders` |
| `library_roots` | `id`, `library_id`, `path`, `media_slot` (`ANY`/`EBOOK`/`AUDIOBOOK`), `is_default`, `last_health_status` | Multi-chemins par bibliothèque |
| `works` | `id`, `uuid`, `library_id`, `library_root_id`, `media_mode` (`EBOOK`/`COMIC`/`AUDIOBOOK`/`BOTH`/`PHYSICAL`), `is_physical`, `title`, `sort_title`, `subtitle`, `description`, `publisher`, `published_date`, `published_year`, `page_count`, `language`, `age_rating`, `content_rating`, `explicit`, `abridged`, `duration_seconds`, `book_cover_path`, `book_cover_hash`, `audio_cover_path`, `audio_cover_hash`, `metadata_match_score`, `sidecar_sync_status`, `monitored`, `excluded`, `acquisition_status` (`NONE`/`WANTED`/`IMPORTED`/`SKIPPED`), `locked_fields_json`, `similar_works_json`, `embedding_vector_blob`, `is_missing`, `is_invalid`, `added_at`, `scanned_at`, `updated_at`, `deleted_at` | Cœur unifié Grimmory `Book` + Bindery `Work` + ABS `LibraryItem`/`Book` |
| `editions` | `id`, `work_id`, `provider`, `foreign_id`, `title`, `isbn10`, `isbn13`, `asin`, `publisher`, `publish_date`, `page_count`, `language`, `format`, `narrator`, `duration_seconds`, `cover_url`, `is_primary`, `locked_fields_json` | Modèle éditions 1:N (Bindery + CWA Hardcover Editions) |
| `media_files` | `id`, `work_id`, `slot` (`EBOOK`/`COMIC`/`AUDIOBOOK`), `role` (`PRIMARY`/`ALTERNATIVE`/`SUPPLEMENTARY`), `is_folder_based`, `file_type`, `extension`, `archive_type`, `is_fixed_layout`, `rel_path`, `file_name`, `size_bytes`, `inode`, `mtime_ms`, `duration_seconds`, `bitrate`, `sample_rate`, `channels`, `codec`, `chapter_count`, `chapters_json`, `audio_tracks_json`, `manually_verified`, `is_missing`, `added_at` | Unifie `BookFile` (Grimmory) + `BookFiles` (Bindery) + `AudioFiles`/`EBookFile` (ABS) + `Data` (Calibre) |
| `file_checksums` | `id`, `media_file_id`, `work_id`, `algorithm` (`KOREADER_MD5`/`SHA256`), `checksum`, `created_at` | Historique **illimité** (CWA) garantissant la sync KOReader après polissage/édition |
| `work_identifiers` | `id`, `work_id`, `edition_id`, `provider_type` (`isbn13`, `isbn10`, `asin`, `hardcover_id`, `hardcover_slug`, `goodreads`, `google`, `openlibrary`, `comicvine`, `audible`, `applebooks`, `bnf`, `dnb`, `nb`, `ranobedb`, `douban`, `lubimyczytac`, `fantlab`, `kobo`, `doi`), `external_id`, `rating`, `review_count` | Table normalisée évitant 35 colonnes externes sur `works` |
| `comic_metadata` | `work_id` (PK), `issue_number`, `volume_name`, `volume_number`, `story_arc`, `story_arc_number`, `alternate_series`, `alternate_issue`, `imprint`, `comic_format`, `black_and_white`, `is_manga`, `reading_direction`, `web_link`, `notes`, `locked_fields_json` | Extension Comics complète (Grimmory) |
| `contributors` | `id`, `name`, `sort_name`, `kind` (`AUTHOR`/`NARRATOR`/`COMIC_CREATOR`), `description`, `image_path`, `image_attribution`, `bio_attribution`, `monitored`, `monitor_mode`, `monitor_latest_count`, `monitor_new_items`, `preferred_media_mode`, `root_folder_id`, `quality_profile_id`, `metadata_profile_id`, `preferred_narrators_json`, `edition_preference`, `locked_fields_json`, `last_synced_at` | Unifie `Author` (Grimmory/Bindery/ABS), `Narrator` et `ComicCreator` |
| `contributor_aliases` & `contributor_identifiers` | Alias pour matching releases/fichiers + IDs multi-providers (`OL`, `hc:`, `bnf:`, `dnb:`, `wikidata:`, `asin`) | Bindery |
| `work_contributors` | `work_id`, `contributor_id`, `role` (`AUTHOR`/`NARRATOR`/`WRITER`/`PENCILLER`/`INKER`/`COLORIST`/`LETTERER`/`COVER_ARTIST`/`EDITOR`), `sort_order` | Relation ordonnée multi-rôles |
| `series` & `work_series` & `series_aliases` | `series` (`id`, `title`, `sort_title`, `description`, `foreign_id`, `provider`, `hardcover_id`, `hardcover_slug`), `work_series` (`work_id`, `series_id`, `position_str`, `position_num`, `source`), `series_aliases`, `work_series_exclusions` | Séries `N:N` avec positions décimales, alias, exclusions et liaisons Hardcover |
| `taxonomies` & `work_taxonomies` | `taxonomies` (`id`, `kind` = `CATEGORY`/`TAG`/`MOOD`/`COMIC_CHARACTER`/`COMIC_TEAM`/`COMIC_LOCATION`, `name`, `normalized_name`) + table de jointure `work_taxonomies` | Taxonomies unifiées nettoyables via Metadata Manager |
| `custom_field_defs` & `work_custom_values` | Définitions de champs personnalisés typés (façon Calibre Custom Columns) + valeurs | Calibre-Web |
| `public_reviews` | `id`, `work_id`, `provider`, `reviewer_name`, `title`, `rating`, `review_date`, `body`, `country`, `spoiler` | Grimmory |
| `works_fts` (FTS5) | Index plein texte `unicode61 remove_diacritics 2` sur titres, sous-titres, auteurs, narrateurs, séries, tags, genres, descriptions, ISBN/ASIN | Remplace `libnusqlite3` nativement dans SQLite |

#### B. Podcasts (2 tables)
| Table | Colonnes clés |
|---|---|
| `podcasts` | `id`, `library_id`, `rel_path`, `title`, `author`, `description`, `feed_url`, `image_url`, `cover_path`, `itunes_id`, `itunes_page_url`, `language`, `podcast_type` (`episodic`/`serial`), `explicit`, `auto_download`, `auto_download_cron`, `max_episodes_to_keep`, `max_new_episodes`, `last_episode_check_at`, `failed_check_count`, `tags_json`, `genres_json`, `added_at` |
| `podcast_episodes` | `id`, `podcast_id`, `guid`, `season`, `episode_number`, `episode_type` (`full`/`trailer`/`bonus`), `title`, `subtitle`, `description`, `pub_date`, `published_at`, `enclosure_url`, `enclosure_size`, `enclosure_type`, `file_path`, `file_size`, `duration_seconds`, `audio_meta_json`, `chapters_json`, `is_downloaded`, `added_at` |

#### C. Organisation, Étagères, Magic Shelves & Playlists (6 tables)
| Table | Colonnes clés |
|---|---|
| `shelves` & `shelf_items` | `shelves` (`id`, `uuid`, `user_id`, `name`, `description`, `icon`, `icon_type`, `is_public`, `sort_json`, `kobo_sync`, `opds_exposed`, `shelf_type` = `STANDARD`/`KOBO`) + `shelf_items` (`shelf_id`, `work_id`, `sort_order`, `added_at`) + `shelf_archives` (pour propager suppressions Kobo) |
| `magic_shelves` & `magic_shelf_cache` | `magic_shelves` (`id`, `user_id`, `name`, `icon`, `icon_type`, `is_public`, `is_system`, `template_key`, `filter_json`, `kobo_sync`, `opds_exposed`), `magic_shelf_cache` (`shelf_id`, `user_id`, `work_ids_json`, `book_count`, `updated_at`), `hidden_magic_shelf_templates` |
| `playlists` & `playlist_items` | `playlists` (`id`, `user_id`, `library_id`, `name`, `description`) + `playlist_items` (`playlist_id`, `item_type` = `WORK`/`PODCAST_EPISODE`, `item_id`, `sort_order`) |

#### D. Lecture, Écoute, Progression, Notebook, Stats & Sync Liseuses (12 tables)
| Table | Colonnes clés |
|---|---|
| `user_work_progress` | `(user_id, work_id)`, `read_status` (9 statuts), `is_archived`, `hide_from_continue`, `personal_rating`, `progress_percent`, `date_started`, `date_finished`, `times_started`, `last_read_at`, `status_modified_at`, `hardcover_blacklist_progress`, `hardcover_blacklist_annotations` |
| `user_file_progress` | `(user_id, media_file_id)` ou `podcast_episode_id` : `position_data` (CFI / page / secondes), `position_href`, `progress_percent`, `content_source_progress_percent`, `current_time_seconds`, `duration_seconds`, `track_index`, `tts_position_cfi`, `source` (`WEB`/`KOBO`/`KOREADER`/`MOBILE`), `device_name`, `updated_at` |
| `user_hidden_series` | `(user_id, series_id)` — masquage de *Continue Series* (ABS) |
| `consumption_sessions` | `id`, `user_id`, `item_type` (`WORK`/`PODCAST_EPISODE`), `item_id`, `media_type` (`EBOOK`/`PDF`/`COMIC`/`AUDIOBOOK`/`PODCAST`), `device_id`, `play_method` (`DIRECT`/`HLS`/`LOCAL`/`WEB_READER`), `start_time`, `end_time`, `duration_seconds`, `start_position`, `end_position`, `progress_delta`, `date_ymd`, `day_of_week`, `metadata_snapshot_json` |
| `notebook_entries` | Table unifiée `id`, `user_id`, `work_id`, `media_file_id`, `entry_type` (`HIGHLIGHT`/`NOTE`/`BOOKMARK`/`PDF_ANNOTATION`), `anchor_type` (`CFI`/`PAGE`/`AUDIO_MS`/`PDF_JSON`), `anchor_value`, `track_index`, `selected_text`, `note_content`, `title`, `style`, `color`, `chapter_title`, `priority`, `kobo_annotation_id`, `hardcover_journal_id`, `version`, `created_at`, `updated_at` |
| `reader_preferences` | `(user_id, scope_type = GLOBAL/WORK, work_id, reader_kind = EBOOK/PDF/COMIC/AUDIO)`, `prefs_json` |
| `reading_goals` | `(user_id, year)`, `target_books`, `target_hours`, `target_pages` |
| `kobo_sync_state` & `kobo_snapshots` & `kobo_span_maps` | `kobo_user_settings` (token, proxy, auto_shelf, seuils), `kobo_synced_books` / `kobo_snapshots` (suivi incrémental + suppressions 2-voies), `kobo_span_maps` (`media_file_id`, `file_hash`, `span_map_json`) |
| `rss_feeds` & `public_shares` | `rss_feeds` (`slug`, `entity_type`, `entity_id`, `owner_name`, `prevent_indexing`, `metadata_json`) ; `public_shares` (`slug`, `item_type`, `item_id`, `password_hash`, `is_downloadable`, `expires_at`, `created_by`) |
| `custom_fonts` & `custom_icons` | Polices utilisateur (`.ttf`/`.otf`/`.woff2`) & icônes SVG custom |

#### E. Ingestion, Drop, Doublons & Acquisition *arr (17 tables)
| Table | Colonnes clés |
|---|---|
| `drop_files` | Sas Yolk Drop : `id`, `file_path`, `file_name`, `size_bytes`, `status` (`PENDING_REVIEW`/`PROCESSING`/`FINALIZED`/`FAILED`), `target_user_id`, `original_meta_json`, `fetched_meta_json`, `error_message` |
| `unmatched_units` | Fichiers/dossiers scannés non appariés pour Adoption UI (`path`, `media_type`, `guessed_author`, `guessed_title`, `series_hint`, `is_ignored`) |
| `metadata_review_queue` | Propositions de métadonnées en attente de validation (`job_id`, `work_id`, `provider`, `confidence`, `candidates_json`, `status`) |
| `duplicate_book_keys` & `duplicate_dismissals` & `duplicate_resolutions` | Index incrémental des doublons (`criteria_fingerprint`, `group_key`), groupes ignorés par user, piste d'audit résolutions + chemins backups |
| `indexers` & `indexer_query_counts` & `prowlarr_instances` | Newznab/Torznab, quotas 24h, cooldowns, épinglage client, sync Prowlarr |
| `download_clients` | 7 types (`sabnzbd`, `nzbget`, `qbittorrent`, `transmission`, `deluge`, `rtorrent`, `slskd`), `path_remap_json`, catégories par média |
| `quality_profiles`, `metadata_profiles`, `delay_profiles` | Profils de décision, formats ordonnés, upgrades/cutoff, délais Usenet vs Torrent |
| `downloads` & `pending_releases` & `blocklist` | FSM 11 états (`held_payload`, `stalled_since`, `is_upgrade`), releases parkées par délai/freeleech, blocklist scopée `BOOK`/`RELEASE` |
| `series_monitoring`, `book_search_holds`, `import_lists`, `import_list_exclusions` | Veille séries, gels dates futures, listes Hardcover |
| `requests` | Requêtes utilisateurs (`user_id`, `kind`, `foreign_id`, `title`, `author_name`, `media_mode`, `language`, `status`, `reviewer_id`, `work_id`) |
| `recommendations` & `recommendation_dismissals` | Moteur Discover externe + exclusions livre/auteur |
| `migration_runs` & `migration_provenance` & `migration_snapshots` | Traçabilité et **Rollback complet** des imports Calibre / ABS / Readarr / Grimmory |
| `acquisition_history` | Journal immuable (redaction secrets) : grabs, imports, upgrades, échecs, langue corrigée, rejets |

#### F. Utilisateurs, Sécurité, Email, Tâches, Notifications & Système (14 tables)
| Table | Colonnes clés |
|---|---|
| `users`, `user_permissions`, `content_restrictions` | Comptes (`argon2id`, `role_preset`, `session_epoch`, `oidc_sub`, `oidc_issuer`, `auto_approve_requests`, `auto_approve_daily_limit`, `locale`, `theme`, `ui_font`, `avatar_path`), permissions granulaires, restrictions `ALLOW_ONLY`/`EXCLUDE` |
| `user_sessions`, `session_revocations`, `api_keys`, `remote_auth_tokens`, `devices` | Sessions refresh + grâce 10m, denylist déconnexion, OIDC backchannel sessions, API keys hashées, Magic Links QR (10m), empreintes appareils |
| `oidc_group_mappings` | Mapping groupes IdP → rôle / permissions / bibliothèques |
| `protocol_credentials` | Identifiants dédiés OPDS/Komga (BCrypt + `opds_sort_order` + menu custom) et KOReader (MD5 / Basic) |
| `email_providers`, `ereader_devices` | Multi-SMTP / Gmail OAuth2 (`shared`), liseuses utilisateurs & partagées (`subject`, `auto_send_enabled`) |
| `custom_metadata_providers` | Providers OpenAPI 3.0 externes (`name`, `media_type`, `url`, `auth_header_enc`) |
| `scheduled_jobs`, `task_history`, `task_cron_configs` | Persistance & réhydratation des jobs différés, historique tâches + `%`, crons 6-champs éditables |
| `notification_channels`, `notification_deliveries` | Canaux Webhook/ntfy/Apprise/Email + **Outbox SQLite persistante** |
| `settings`, `user_settings`, `audit_logs`, `system_logs`, `user_activity_events` | Registre global (secrets chiffrés AES-GCM), réglages user, journal d'audit 50 actions, logs structurés SQLite, télémétrie analytique (Search Success Rate, pipelines) |

---

## 4. Architecture Frontend Vue.js 3 (BFF Pattern)

### Stack Frontend Cible
- **Core** : **Vue 3.5+** (`<script setup lang="ts">`), **TypeScript 5.8+**, **Vite 6+**, **Vue Router 4**, **Pinia** (état UI local/lecteur audio persistant).
- **Données Serveur & Tables** : **`@tanstack/vue-query`** (cache, invalidation WebSocket, keyset infinite scroll), **`@tanstack/vue-table`** + **`@tanstack/vue-virtual`** (vue tableau power-user éditable inline sur 50 000+ livres sans lag).
- **UI & Design System** : **Tailwind CSS 4** + primitives accessibles **Reka UI** (anciennement Radix Vue — garantissant focus trap, ARIA, navigation clavier WCAG AA) + **Lucide Vue Next** + **Chart.js / Apache ECharts** (graphiques Stats, Sankey, Heatmaps, Radars Reading DNA).
- **Moteurs de Lecture Client** :
  - Ebooks : **Foliate.js** (avec adaptateur `streaming-loader.ts` vers l'API BFF).
  - PDF : **`@embedpdf/pdfium`** (WASM) isolé dans une route/iframe dédiée avec en-têtes `COOP: same-origin` / `COEP: credentialless` (validé — [ADR-06](04-decisions-architecture-et-arbitrages.md#adr-06)).
  - Comics : Composant Canvas Vue maison (pré-dimensions serveur, Webtoon, RTL, Loupe, Diaporama, Rotation/Miroir).
  - Audio : **`hls.js`** + HTML5 `<audio>` + **Cast SDK** + Media Session API, monté dans un composant global persistant (`AppShell.vue`) afin que la lecture audio **ne s'interrompe jamais** lors de la navigation ou de l'ouverture simultanée d'un ebook !
- **i18n & PWA** : **`vue-i18n`** avec chargement paresseux (`import.meta.glob`), **`vite-plugin-pwa`** (manifeste standalone), script pré-peinture `theme-bootstrap.js` anti-FOUC.
- **Mode Léger E-Ink** : route/rendu serveur Thymeleaf ou bundle minimal dédié (`/lite/*`) détecté sur User-Agent Kindle/Kobo/Tolino/Boox (zéro JS lourd, pagination liens classiques, téléchargement direct, connexion QR Code).

### Contrat BFF (Backend-for-Frontend)
- **Authentification Web** : cookies `HttpOnly` + `SameSite=Lax` + `Secure` (jamais de JWT stocké dans `localStorage` pour l'interface web, éliminant le vol de token par XSS !) couplés à un cookie/en-tête CSRF (`X-CSRF-Token` + `X-Requested-With: yolk-ui`).
- **Endpoint agrégés BFF** : les vues riches (Dashboard, Fiche Œuvre, Détail Série, Stats) reçoivent des DTOs taillés sur mesure pour éviter les cascades N+1 côté client.
- **Endpoints protocolaires & mobiles isolés** : chaque protocole externe possède sa propre `SecurityFilterChain` Spring Security dédiée (`/api/kobo/**`, `/api/koreader/**`, `/opds/**`, `/komga/**`, `/abs/**`, `/feed/**`, `/share/**`, `/api/v1/mobile/**`) avec son auth spécifique et ses limites de débit propres.

---

## 5. Stratégie de Packaging Docker Unique (Validée — ADR-01 & ADR-11)

### Topologie Multi-Stage du `Dockerfile` Unique (~780 Mo)
1. **Stage 1 (`frontend-build`)** : `node:24-slim` + `npm` → compile l'application Vue 3 (`frontend/dist/`) + assets Foliate / `@embedpdf/pdfium`.
2. **Stage 2 (`backend-build`)** : `maven:3.9-eclipse-temurin-25` → copie `frontend/dist/` dans `backend/src/main/resources/static/`, exécute `flyway` + `jooq-codegen` + audit licences + `mvn package` produisant le Fat JAR Spring Boot.
3. **Stage 3 (`runtime`)** : `eclipse-temurin:25-jre-noble` (Debian/Ubuntu **glibc** requis par Calibre CLI & `pdfium4j`) :
   - Embarque systématiquement :
     - `yolk.jar` (code Yolk 100 % Apache-2.0/MIT)
     - **Calibre CLI** (`ebook-convert`, `ebook-polish`, `CALIBRE_CONFIG_DIR=/config/calibre` pour les plugins utilisateur) avec **patch ELF Qt6 automatique au boot** (`strip --remove-section=.note.ABI-tag` sur `libQt6*.so*` si noyau hôte Linux `< 6.0`)
     - **`ffmpeg` & `ffprobe`** (HLS, M4B, embedding tags/couvertures/chapitres, probing)
     - **`kepubify`** (amd64/arm64 vérifié SHA-256)
     - **`pdfium4j`** natif + **`libarchive` / `7zz`** (CBZ/CBR/CB7 sans dépendance propriétaire `junrar`)
     - `tzdata`, `gosu` (exécution non-root dynamique `PUID`/`PGID`), et `THIRD_PARTY_NOTICES` complet.
   - `HEALTHCHECK` intégré via sous-commande autonome `java -jar /app/yolk.jar healthcheck` (ou `curl`) sur `/health/live`.

### Volumes & Variables d'Environnement Essentiels
| Volume / Variable | Rôle |
|---|---|
| `/config` | Base `yolk.db` (disque local obligatoire), `covers/`, `fonts/`, `icons/`, `backups/`, `logs/`, `cache/` |
| `/libraries` | Répertoires bibliothèques (local ou montage NAS NFS/SMB) |
| `/ingest` | Dossier surveillé **Yolk Drop / Auto-Ingest** (supporte `/ingest/<username>/`) |
| `/downloads` | Dossier partagé avec les clients Torrent/Usenet (même FS que `/libraries` pour hardlinks instantanés) |
| `PUID`, `PGID`, `TZ` | Permissions fichiers & fuseau horaire |
| `YOLK_PORT` (défaut `8080`), `YOLK_BASE_PATH` | Port & sous-chemin reverse proxy |
| `YOLK_STORAGE_MODE` (`LOCAL` / `NETWORK`) | Bascule watcher inotify ↔ polling & garde-fous écriture NAS |
| `YOLK_AUTH_MODE` (`enabled` / `local-only` / `proxy` / `disabled`), `YOLK_TRUSTED_PROXIES` | Mode d'auth + garde fail-closed proxy |
| `YOLK_FORCE_DISABLE_OIDC` | Coupe-circuit d'urgence si IdP OIDC cassé |
| `YOLK_ALLOW_LINK_LOCAL_SERVICES` | Support SSRF Podman rootless (`pasta`) |
