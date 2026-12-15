# Inventaire Fonctionnel & Architectural Exhaustif — Calibre-Web Automated (CWA)

> **Dépôt analysé** : `crocodilestick/Calibre-Web-Automated` (v4.0.8 au moment de l'inspection, fork enrichi de `janeczku/calibre-web`) + Wiki officiel (`cwa-wiki/`).
> **Convention d'attribution** : Chaque fonctionnalité est explicitement balisée **[Socle CW]** (héritée de Calibre-Web) ou **[Ajout CWA]** / **[Amélioration CWA]** (développement ou refonte spécifique à Calibre-Web Automated).

---

## 1. Identité, Stack Technique & Architecture Runtime

### 1.1 Identité du projet & philosophie
- **Nom** : Calibre-Web Automated (CWA), licence GPL-3.0-or-later (`LICENSE`, `README.md`).
- **Positionnement** : **[Ajout CWA]** Remplacement clé en main (*drop-in replacement*) de Calibre-Web visant à éliminer la nécessité de maintenir une instance Calibre Desktop séparée. CWA combine l'interface web de Calibre-Web avec les binaires CLI officiels de Calibre, un pipeline d'ingestion/conversion/polissage entièrement automatisé, une gestion avancée des doublons, des étagères dynamiques (*Magic Shelves*), un centre de statistiques complet et une synchronisation liseuses étendue (Kobo, KOReader, Hardcover).
- **Versioning** : Version courante observée dans les changelogs : **v4.0.8** (`changelogs/V4/v4.0.8/release-v4.0.8.md`), version injectée dans `/app/CWA_RELEASE` au build Docker (`Dockerfile`).

### 1.2 Stack Applicative & Dépendances Python
- **Runtime Python** : **[Amélioration CWA]** **Python 3.13** compilé/installé dans un virtualenv `/lsiopy` basé sur `ghcr.io/linuxserver/baseimage-ubuntu:noble` (`Dockerfile`).
- **Framework Web** : **[Socle CW]** Flask (`Flask >= 1.0.2`), Jinja2, Werkzeug, Flask-Babel (`>= 4.0.0`), Flask-Principal, Flask-WTF (protection CSRF), Flask-Limiter (limitation de débit), Flask-Dance (OAuth 2.0), Flask-SimpleLDAP (`requirements.txt`, `cps/__init__.py`).
- **Authentification interne** : **[Socle CW]** Fork vendored de Flask-Login dans `cps/cw_login/`.
- **Protection SSRF interne** : **[Socle CW]** Fork vendored d'`advocate` dans `cps/cw_advocate/` (interdit les requêtes vers localhost / RFC1918 lors du téléchargement d'URL de couvertures).
- **Serveur WSGI** : **[Socle CW]** Tornado WSGI (`cps/tornado_wsgi.py`) ou Gevent WSGI (`cps/gevent_wsgi.py`) orchestré par `cps/server.py` (`WebServer`), avec support TLS natif (`config_certfile`, `config_keyfile`) et gestion `SIGUSR1` via `faulthandler` **[Ajout CWA]** pour dumper les piles de threads en cas de deadlock (`cps/main.py`, `root/etc/s6-overlay/s6-rc.d/cwa-web-watchdog/run`).
- **Reverse Proxy** : **[Socle CW + Amélioration CWA]** `werkzeug.middleware.proxy_fix.ProxyFix` (nombre de proxies configurables via `TRUSTED_PROXY_COUNT`, défaut `1`) + middleware `ReverseProxied` (`cps/reverseproxy.py`, `cps/__init__.py`) gérant `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host`, `X-Script-Name`.
- **ORM & Accès Base de Données** : **[Socle CW + Amélioration CWA]** SQLAlchemy (`1.3` à `2.1`, `cps/db.py`, `cps/ub.py`) + `sqlite3` natif Python dans les scripts CLI CWA (`scripts/cwa_db.py`).
- **Planificateur de tâches** : **[Socle CW + Amélioration CWA]** APScheduler (`cps/services/background_scheduler.py`, `cps/schedule.py`) couplé à un worker monothread (`WorkerThread` dans `cps/services/worker.py`) et à une persistance SQLite des tâches différées CWA (`cwa_scheduled_jobs`).
- **Bibliothèques métier notables** (`requirements.txt`) : `lxml`, `beautifulsoup4`, `curl-cffi` (scraping anti-bot Kobo/Amazon), `PyPDF` / `pypdf`, `Wand` (binding ImageMagick), `Pillow`, `mutagen` (métadonnées audio), `comicapi` / `rarfile` / `py7zr` (BD/comics), `PyDrive2` + `google-api-python-client` (Google Drive & Gmail OAuth), `cryptography` (Fernet), `Unidecode`, `iso-639`, `polib` (détection des traductions manquantes), `scholarly`, `charset-normalizer`, `chardet`, `bleach` / `nh3`, `APScheduler`, `requests`.

### 1.3 Architecture Multi-Bases SQLite
CWA s'appuie sur **trois bases SQLite distinctes** :
1. **`metadata.db`** (`/calibre-library/metadata.db` ou chemin splitté) — **[Socle CW + Extension CWA]** : Base native Calibre contenant le catalogue de livres.
   - **[Amélioration CWA]** Pool SQLAlchemy `QueuePool(pool_size=5, max_overflow=30)` avec sessions par thread (`scoped_session`) et verrou réentrant `RLock` lors des reconnexions (`reconnect_db`) pour éviter les deadlocks GIL/SQLite UDF (`cps/db.py`).
   - Attache automatiquement `app.db` sous l'alias `app_settings` sur les connexions `CalibreDB`, et enregistre les UDF SQLite Calibre : `title_sort`, `uuid4`, `lower` (normalisation Unicode via `unidecode`).
   - **[Ajout CWA]** Ajoute une table personnalisée `book_format_checksums` lorsque KOReader Sync est activé (`cps/progress_syncing/models.py`).
2. **`app.db`** (`/config/app.db`) — **[Socle CW + Extensions CWA]** : Base utilisateurs, réglages globaux, étagères, états Kobo, OAuth, bookmarks, miniatures, et tables CWA ajoutées (`magic_shelf`, `kosync_progress`, `kobo_annotation_sync`, `hardcover_*`, `opds_*`, `dismissed_duplicate_groups`).
   - Chiffrement Fernet des mots de passe SMTP et LDAP (`mail_password_e`, `config_ldap_serv_password_e`) via une clé stockée dans `/config/.key` (`cps/config_sql.py`).
3. **`cwa.db`** (`/config/cwa.db`) — **[Ajout CWA]** : Base dédiée aux pipelines d'automatisation CWA (settings CWA, historiques d'imports, conversions, enforcements, corrections EPUB, jobs planifiés persistants, télémétrie utilisateur, cache & index de doublons, statistiques Hardcover) gérée par `scripts/cwa_db.py` et `scripts/cwa_schema.sql`.

### 1.4 Binaires Externes Embarqués & Outils Système
Tous préinstallés et préconfigurés automatiquement dans l'image Docker (`Dockerfile`, `root/etc/s6-overlay/s6-rc.d/cwa-init/run`) :
- **Calibre 9.1.0** (`/app/calibre`, symlinks `/usr/bin/calibredb`, `/usr/bin/ebook-convert`, `/usr/bin/ebook-polish`, `/usr/bin/ebook-meta`, etc.) — **[Ajout CWA]**.
  - Compatibilité noyau Linux < 6.0 : **[Ajout CWA]** `cwa-init/run` détecte `uname -r < 6.0` et supprime automatiquement la section ELF `.note.ABI-tag` des bibliothèques `libQt6*.so*` via `strip --remove-section=.note.ABI-tag` (avec fichier sentinelle `/app/calibre/.qt6_processed`).
  - Support des **plugins Calibre** : montage `/config/.config/calibre/plugins` + `/config/.config/calibre/customize.py.json`, variable `CALIBRE_CONFIG_DIR=/config/.config/calibre` et `HOME=/config` transmis dans l'environnement des sous-processus Calibre (`Dockerfile`, `scripts/ingest_processor.py`).
- **Kepubify v4.0.4** (`/usr/bin/kepubify`) — **[Ajout CWA]** préinstallé pour la conversion EPUB → KEPUB (batch et à la volée Kobo).
- **ImageMagick 6 + Ghostscript** — **[Socle CW + Configuration CWA]** pour la génération de miniatures, la conversion de couvertures et l'extraction de couvertures PDF. `root/defaults/policy.xml` (symlinké vers `/etc/ImageMagick-6/policy.xml`) autorise explicitement `coder="PDF"` en lecture tout en bloquant `PS/PS2/PS3/EPS/XPS`, `HTTP/HTTPS/URL` et les lectures indirectes `@*`, avec limites mémoire (`256MiB`), map (`512MiB`), disk (`1GiB`).
- **UnRAR** (`ghcr.io/linuxserver/unrar`) — **[Ajout CWA]** préinstallé pour l'extraction des couvertures/métadonnées CBR.
- **inotify-tools (`inotifywait`)** — **[Ajout CWA]** surveillance temps réel des dossiers d'ingestion et de logs de métadonnées.
- **lsof 4.99.5** — **[Ajout CWA]** compilé depuis les sources dans le `Dockerfile` spécifiquement pour corriger un blocage infini sur grands FD (issue #654), utilisé pour vérifier qu'un fichier en cours d'écriture dans `/cwa-book-ingest` n'est plus ouvert.
- **sqlite3, zip, gettext, jq, curl, binutils (`strip`/`readelf`)**.

### 1.5 Architecture Conteneur, Supervision s6-overlay & Mode Partage Réseau
- **Supervision s6-overlay v3** (`root/etc/s6-overlay/s6-rc.d/`), tous les processus d'écriture exécutés sous l'utilisateur non-root `abc` (`PUID`/`PGID` LinuxServer) :
  - **Services oneshot (démarrage)** :
    1. `calibre-binaries-setup` : vérifie et finalise `/app/calibre/calibre_postinstall` si nécessaire (timeout 300s).
    2. `cwa-init` : vérifie dossiers, crée l'arborescence `/config/processed_books/{converted,imported,failed,fixed_originals,duplicate_resolutions}`, `/config/log_archive`, `/config/.cwa_conversion_tmp`, initialise `app.db` et force les chemins binaires (`kepubify`, `ebook-convert`, `/usr/bin`), nettoie les verrous orphelins `/tmp/*.lock`, applique le thème sombre `caliBlur`, crée `/config/user_profiles.json`, ajuste les permissions (sauf en `NETWORK_SHARE_MODE`), patch Qt6 ABI si noyau < 6.0, récupère la dernière release GitHub vers `/app/CWA_STABLE_RELEASE`.
    3. `cwa-auto-library` : exécute `scripts/auto_library.py` pour détecter ou créer automatiquement `metadata.db` (désactivable via `DISABLE_LIBRARY_AUTOMOUNT=true`).
    4. `cwa-process-recovery` : nettoie les répertoires/fichiers temporaires > 60 min, réinitialise `/config/cwa_ingest_status` si bloqué en `processing` > 30 min, corrige la propriété `abc:abc` des fichiers d'état d'ingest, détecte les processus CWA orphelins.
    5. `cwa-checksum-backfill` : lance `scripts/generate_book_checksums.py` au démarrage pour calculer les empreintes partielles MD5 KOReader manquantes (uniquement si `koreader_sync_enabled=1`).
  - **Services longrun (daemons permanents)** :
    1. `svc-calibre-web-automated` : lance `cps.py` en tant que `abc` (port par défaut `8083`, surchargeable via `CWA_PORT_OVERRIDE`).
    2. `cwa-ingest-service` : surveille `/cwa-book-ingest`, gère file de retry, debounce post-batch et nettoyage de fichiers temporaires.
    3. `metadata-change-detector` : surveille `/app/calibre-web-automated/metadata_change_logs` et invoque `scripts/cover_enforcer.py --log` sous `abc`.
    4. `cwa-auto-zipper` : exécute `scripts/auto_zip.py` (archivage quotidien à 23h59 selon `TZ`).
    5. `cwa-web-watchdog` : **[Ajout CWA]** sonde périodiquement `http(s)://127.0.0.1:$PORT/health/live` (défaut : toutes les 30s, timeout 10s, 6 échecs consécutifs, période de grâce 180s). En cas de gel de `cps.py`, envoie `SIGUSR1` pour dumper toutes les piles Python dans les logs, attend 3s, puis envoie `SIGKILL` afin que s6 redémarre proprement le serveur web (`root/etc/s6-overlay/s6-rc.d/cwa-web-watchdog/run`).
- **Network Share Mode (`NETWORK_SHARE_MODE=true`)** — **[Ajout CWA]** :
  - Désactive le mode SQLite WAL sur `metadata.db` et `app.db` (prévention corruption/verrous NFS/SMB).
  - Ignore les `chown -R abc:abc` récursifs sur `/config`, `/calibre-library`, `/cwa-book-ingest`.
  - Ignore `PRAGMA quick_check`.
  - Bascule automatiquement `cwa-ingest-service` et `metadata-change-detector` d'`inotifywait` vers le watcher par polling `scripts/watch_fallback.py` (intervalle 5s, stabilisation 1,5s / 2 scans identiques). Ce basculement est aussi **auto-détecté sous Docker Desktop / WSL2 / LinuxKit** ou forcé manuellement via `CWA_WATCH_MODE=poll`.
- **Déploiement** : `docker-compose.yml`, `docker-compose.yml.dev`, script de build local `build.sh`, et manifestes **Kubernetes** + Istio Gateway dans `kubernetes/` (`deployment.yaml`, `service.yaml`, `pvc-config.yaml`, `pvc-library.yml`, `gateway-istio.yaml`).
- **Split Library (Bibliothèque scindée)** : **[Socle CW + Extension complète CWA]** `config_calibre_split` + `config_calibre_split_dir` permet de stocker `metadata.db` sur un disque local rapide (SSD) et les fichiers livres sur un NAS. CWA propage `CALIBRE_OVERRIDE_DATABASE_PATH` dans tous ses scripts (`ingest_processor.py`, `convert_library.py`, `cover_enforcer.py`, `kindle_epub_fixer.py`, `generate_book_checksums.py`).
- **Variables d'environnement principales** (`Dockerfile`, `cps/constants.py`, `cps/__init__.py`, `cwa-wiki/Configuration.md`) :
  - `PUID`, `PGID`, `TZ`, `CWA_PORT_OVERRIDE` (défaut `8083`), `NETWORK_SHARE_MODE`, `CWA_WATCH_MODE` (`inotify`/`poll`), `DISABLE_LIBRARY_AUTOMOUNT`, `HARDCOVER_TOKEN`, `TRUSTED_PROXY_COUNT`, `SESSION_COOKIE_SECURE`, `COOKIE_PREFIX`, `SECRET_KEY`, `OAUTH_SSL_STRICT`, `SMTP_ALLOW_UNVERIFIED_SSL`, `CWA_COVER_DOWNLOAD_MAX_BYTES`, `CALIBRE_DBPATH`, `CALIBRE_CONFIG_DIR`, `CACHE_DIR`, `APP_MODE`, `DEVELOP_ON`, `CWA_WATCHDOG`, `CWA_WATCHDOG_INTERVAL`, `CWA_WATCHDOG_TIMEOUT`, `CWA_WATCHDOG_FAILURES`, `CWA_WATCHDOG_GRACE`, `CWA_INGEST_*` (tunables internes de stabilité/queue/debounce).

---

## 2. Modèle de Domaine & Entités

### 2.1 Base Catalogue Calibre — `metadata.db` (`cps/db.py`)
- **[Socle CW]** Entités natives Calibre mappées par SQLAlchemy :
  - `Books` (`books`) : `id`, `title`, `sort`, `author_sort`, `timestamp` (date d'ajout UTC), `pubdate`, `series_index` (float/string), `last_modified`, `path` (chemin relatif `Author/Title (id)`), `has_cover`, `uuid`, `isbn` (colonne legacy optionnelle selon version Calibre).
  - `Authors` (`authors`) : `id`, `name`, `sort`, `link` (relation N-N `books_authors_link`, ordre préservé via `ordered_authors`).
  - `Tags` (`tags`) : `id`, `name` (relation N-N `books_tags_link`).
  - `Series` (`series`) : `id`, `name`, `sort` (relation N-N `books_series_link`).
  - `Ratings` (`ratings`) : `id`, `rating` (échelle Calibre entière `0..10`, affichée `0..5` étoiles par pas de 0.5/1, relation N-N `books_ratings_link`).
  - `Languages` (`languages`) : `id`, `lang_code` (ISO 639-2/3, traduit à la volée via `isoLanguages.py`, relation N-N `books_languages_link`).
  - `Publishers` (`publishers`) : `id`, `name`, `sort` (relation N-N `books_publishers_link`).
  - `Comments` (`comments`) : `id`, `book`, `text` (HTML description/synopsis).
  - `Identifiers` (`identifiers`) : `id`, `book`, `type`, `val`. Supporte la génération automatique d'URL formatées pour 20+ types : `isbn`, `doi`, `amazon`, `amazon_de/fr/jp/uk/...`, `google`, `goodreads`, `douban`, `babelio`, `kobo`, `barnesnoble`, `litres`, `issn`, `isfdb`, `lubimyczytac`, `databazeknih`, `ibdb`, `storygraph`, `smashwords`, `ebooks`, `hardcover-id`, `hardcover-slug`, `hardcover-edition`.
  - `Data` (`data`) : `id`, `book`, `format` (ex: `EPUB`, `PDF`, `KEPUB`, `M4B`), `uncompressed_size`, `name` (nom de fichier sans extension).
  - `Library_Id` (`library_id`) : UUID unique de la bibliothèque Calibre.
  - `Metadata_Dirtied` (`metadata_dirtied`) : file des livres dont le `metadata.opf` doit être sauvegardé.
  - `CustomColumns` (`custom_columns`) : métadonnées des colonnes personnalisées Calibre (`id`, `label`, `name`, `datatype`, `mark_for_delete`, `editable`, `display`, `is_multiple`, `normalized`). Création dynamique des classes ORM `custom_column_<id>` et tables de liaison `books_custom_column_<id>_link` pour les types `text`, `rating`, `enumeration`, `series`, `float`, `int`, `bool`, `datetime`, `comments` (`cc_exceptions = ['composite', 'series']` pour certains écrans d'édition).
- **[Ajout CWA]** Table supplémentaire dans `metadata.db` (`cps/progress_syncing/models.py`) :
  - `BookFormatChecksum` (`book_format_checksums`) : `id`, `book` (`FK books.id ON DELETE CASCADE`), `format` (`COLLATE NOCASE`), `checksum` (MD5 partiel 32 car.), `version` (`'koreader'`), `created` (`TIMESTAMP`), avec 4 index (`idx_checksum`, `idx_checksum_version`, `idx_book_format`, `idx_created`). Migration automatique *in-place* si la contrainte `ON DELETE CASCADE` manque.

### 2.2 Base Application & Utilisateurs — `app.db` (`cps/ub.py`, `cps/config_sql.py`)
- **[Socle CW]** Entités Calibre-Web :
  - `Settings` (`settings`) : configuration globale (chemins, SMTP/Gmail, LDAP, OAuth, Kobo, OPDS, sécurité, thèmes, visibilité par défaut, restrictions par défaut, planification, Goodreads, etc.).
  - `Flask_Settings` (`flask_settings`) : clé secrète `flask_session_key` persistée.
  - `User` (`user`) : `id`, `name`, `email`, `role` (bitmask 9 rôles), `password` (hash Werkzeug), `kindle_mail` (multi-emails séparés par virgules), `locale`, `sidebar_view` (bitmask visibilité), `default_language`, `denied_tags`, `allowed_tags`, `denied_column_value`, `allowed_column_value`, `view_settings` (JSON des préférences de tri/colonnes/OPDS), `kobo_only_shelves_sync`.
  - `User_Sessions` (`user_session`) : sessions serveur/remember-me (`session_key`, `user_id`).
  - `OAuth` (`oauth`, Flask-Dance) & `OAuthProvider` (`oauthProvider`) : jetons et configuration des fournisseurs OAuth.
  - `Shelf` (`shelf`) : `id`, `uuid`, `name`, `is_public`, `user_id`, `kobo_sync`, `created`, `last_modified`.
  - `BookShelf` (`book_shelf_link`) : `id`, `book_id`, `order`, `shelf`, `date_added`.
  - `ShelfArchive` (`shelf_archive`) : traçage des étagères supprimées pour propager les suppressions vers Kobo (`uuid`, `user_id`, `last_modified`).
  - `ReadBook` (`book_read_link`) : `id`, `book_id`, `user_id`, `read_status` (`STATUS_UNREAD=0`, `STATUS_FINISHED=1`, `STATUS_IN_PROGRESS=2`), `last_modified`, `last_time_started_reading`, `times_started_reading`.
  - `Bookmark` (`bookmark`) : `id`, `user_id`, `book_id`, `format`, `bookmark_key` (CFI EPUB, numéro de page Comic, position audio).
  - `ArchivedBook` (`archived_book`) : `id`, `user_id`, `book_id`, `is_archived`, `last_modified`.
  - `KoboSyncedBooks` (`kobo_synced_books`), `KoboReadingState` (`kobo_reading_state`), `KoboBookmark` (`kobo_bookmark`), `KoboStatistics` (`kobo_statistics`).
  - `Downloads` (`downloads`) : historique `(book_id, user_id)`.
  - `Registration` (`registration`) : liste blanche/noire de domaines d'inscription (`domain`, `allow`).
  - `RemoteAuthToken` (`remote_auth_token`) : `token_type=0` (Magic Link connexion distante, expire en 10 min), `token_type=1` (Token permanent Kobo Sync).
  - `Thumbnail` (`thumbnail`) : `entity_id`, `format` (`JPEG`/`WEBP`), `type` (`BOOK_COVER`/`SERIES`), `resolution` (`OG`/`SM`/`MD`/`LG`), `filename` (nommage déterministe `book_<id>_r<res>.jpg` / `series_<id>_r<res>.jpg`), `generated_at`, `expiration`.
- **[Ajouts CWA dans `app.db`]** :
  - Colonnes ajoutées à `user` : `kindle_mail_subject`, `opds_only_shelves_sync`, `hardcover_token`, `theme`, `auto_send_enabled`, `allow_additional_ereader_emails`.
  - Colonnes ajoutées à `settings` : `config_kobo_sync_magic_shelves`, `config_hardcover_sync`, `config_hardcover_annotations_sync`, `config_hardcover_token`, `config_reverse_proxy_auto_create_users`, `config_ldap_auto_create_users`, `config_oauth_redirect_host`, `config_disable_standard_login`, `config_enable_oauth_group_admin_management`.
  - Colonnes ajoutées à `oauthProvider` : `oauth_base_url`, `oauth_authorize_url`, `oauth_token_url`, `oauth_userinfo_url`, `oauth_admin_group`, `metadata_url`, `scope`, `username_mapper`, `email_mapper`, `login_button`.
  - `MagicShelf` (`magic_shelf`) : `id`, `user_id`, `name`, `is_public`, `is_system`, `rules` (JSON arbre récursif AND/OR), `icon` (emoji), `kobo_sync`, `created`, `last_modified`.
  - `MagicShelfCache` (`magic_shelf_cache`) : cache DB des IDs de livres par étagère magique (`shelf_id`, `user_id`, `book_ids` JSON, `book_count`, `updated_at`, TTL 30 min + invalidation à minuit UTC).
  - `HiddenMagicShelfTemplate` (`hidden_magic_shelf_templates`) : masquage par utilisateur de templates système (`user_id`, `template_key`).
  - `OPDSShelfExposure` (`opds_shelf_exposure`) & `OPDSMagicShelfExposure` (`opds_magic_shelf_exposure`) : contrôle fin d'exposition des étagères classiques et magiques dans OPDS par utilisateur.
  - `DismissedDuplicateGroup` (`dismissed_duplicate_groups`) : groupes de doublons ignorés par utilisateur (`group_hash`, `user_id`, `book_ids`, `dismissed_at`).
  - `KoboAnnotationSync` (`kobo_annotation_sync`) : mapping bidirectionnel annotations Kobo ↔ entrées de journal Hardcover (`user_id`, `book_id`, `kobo_annotation_id`, `hardcover_journal_id`, `highlighted_text`, `note_text`, `progress_percent`, `synced_at`).
  - `HardcoverBookBlacklist` (`hardcover_book_blacklist`) : exclusion par livre de la synchro progression et/ou annotations vers Hardcover.
  - `HardcoverMatchQueue` (`hardcover_match_queue`) : file de révision manuelle des correspondances Hardcover ambiguës (`book_id`, `book_title`, `book_authors`, `search_query`, `hardcover_results` JSON top 5, `confidence_scores` JSON, `reviewed`, `review_action`, `reviewed_at`, `reviewed_by`).
  - `KOSyncProgress` (`kosync_progress`) : progression KOReader (`user_id` FK `ON DELETE CASCADE`, `document`, `progress`, `percentage`, `device`, `device_id`, `timestamp`).

### 2.3 Base Automatisation & Analytique CWA — `cwa.db` (`scripts/cwa_schema.sql`, `scripts/cwa_db.py`)
Entièrement **[Ajout CWA]**, avec auto-migration de schéma et réparation automatique de chaînes JSON mal quotées :
- `cwa_enforcement` : journal des exécutions Cover/Metadata Enforcer (`timestamp`, `book_id`, `book_title`, `author`, `file_path`, `trigger_type`).
- `cwa_import` : journal des livres importés par l'ingest (`timestamp`, `filename`, `original_backed_up`).
- `cwa_conversions` : journal des conversions (`timestamp`, `filename`, `original_format`, `end_format`, `original_backed_up`).
- `epub_fixes` : journal des réparations EPUB Fixer (`timestamp`, `filename`, `manually_triggered`, `num_of_fixes_applied`, `original_backed_up`, `file_path`, `fixes_applied` texte multi-lignes).
- `cwa_settings` : table singleton contenant **60+ paramètres** (ingest, auto-convert, auto-backup, EPUB fixer, auto-metadata, hiérarchie/activation des providers, auto-send, Hardcover auto-fetch, détection/résolution doublons, KOReader sync, archivage cleanup, notifications, UI mobile blur, limite téléchargement couvertures).
- `cwa_scheduled_jobs` : persistance des jobs différés (`job_type` = `auto_send` | `convert_library` | `epub_fixer`, `book_id`, `user_id`, `username`, `title`, `run_at_utc`, `state` = `scheduled` | `dispatched` | `cancelled`, `scheduler_job_id`) réhydratés au démarrage de Flask (`cps/schedule.py`).
- `cwa_user_activity` : journal analytique (`timestamp`, `user_id`, `user_name`, `event_type` ∈ `LOGIN`, `LOGIN_FAILED`, `DOWNLOAD`, `READ`, `SEARCH`, `EMAIL`, `KOBO_SYNC`, `OPDS_ACCESS`, `SHELF_ADD`, `SHELF_REMOVE`, `MAGIC_SHELF_VIEW`, `item_id`, `item_title`, `extra_data` JSON enrichi avec `device_type` desktop/tablet/mobile).
- `hardcover_match_queue` & `hardcover_auto_fetch_stats` : statistiques historiques des lots d'auto-fetch Hardcover (`books_processed`, `auto_matched`, `queued_for_review`, `skipped_no_results`, `errors`, `avg_confidence`).
- `cwa_duplicate_cache` : cache singleton des groupes de doublons (`duplicate_groups_json`, `total_count`, `scan_timestamp`, `last_scanned_book_id`, `scan_pending`).
- `cwa_duplicate_book_keys` : index persistant des clés normalisées de doublons par livre (`book_id`, `criteria_fingerprint`, `group_key`, `title`, `author`, `language`, `series`, `publisher`, `formats_json`).
- `cwa_duplicate_resolutions` : piste d'audit des résolutions de doublons (`timestamp`, `trigger_type` manual/automatic, `strategy`, `group_hash`, `kept_book_id`, `deleted_book_ids`, `backup_paths`, `user_id`).

---

## 3. Formats Médias Supportés & Traitement Fichiers

### 3.1 Formats Supportés
- **Formats autorisés à l'upload web** (`cps/constants.py` `EXTENSIONS_UPLOAD`, 32 extensions) — **[Socle CW + Ajouts CWA]** :
  - Ebooks : `epub`, `kepub`, `mobi`, `azw`, `azw3`, `prc`, `kfx`, `kfx-zip`, `acsm`, `pdf`, `txt`, `fb2`, `html`, `rtf`, `lit`, `doc`, `docx`, `odt`, `djvu`, `djv`.
  - Bandes dessinées / Comics : `cbr`, `cbz`, `cbt`, `cb7`.
  - Audio : `mp3`, `mp4`, `ogg`, `opus`, `wav`, `flac`, `m4a`, `m4b`.
- **Formats reconnus par le pipeline Auto-Ingest / Auto-Convert** (`scripts/ingest_processor.py`, `cps/cwa_functions.py`, `root/etc/s6-overlay/s6-rc.d/cwa-ingest-service/run`) — **[Ajout CWA]** :
  - 33 formats livres : `acsm`, `azw`, `azw3`, `azw4`, `cbz`, `cbr`, `cb7`, `cbc`, `chm`, `djvu`, `docx`, `epub`, `fb2`, `fbz`, `html`, `htmlz`, `kepub`, `kfx`, `kfx-zip`, `lit`, `lrf`, `mobi`, `odt`, `pdf`, `prc`, `pdb`, `pml`, `rb`, `rtf`, `snb`, `tcr`, `txt`, `txtz`.
  - 3 formats audiobooks traités par `scripts/audiobook.py` : `m4b`, `m4a`, `mp4`.
- **Formats convertibles manuellement dans Calibre-Web** (`cps/constants.py` `EXTENSIONS_CONVERT_FROM/TO`) : `azw`, `azw3`, `cbz`, `cbr`, `cbc`, `chm`, `djvu`, `docx`, `epub`, `fb2`, `fbz`, `html`, `htmlz`, `lit`, `lrf`, `mobi`, `odt`, `pdf`, `prc`, `pdb`, `pml`, `rb`, `rtf`, `snb`, `tcr`, `txt`, `txtz`, `kepub` (selon direction).
- **Extraction de métadonnées natives à l'import** (`cps/uploader.py`, `cps/epub.py`, `cps/comic.py`, `cps/fb2.py`, `cps/audio.py`) — **[Socle CW]** :
  - EPUB : parsing `META-INF/container.xml` + `content.opf` (Dublin Core, `calibre:series`, couverture via manifest/guide/cover XHTML, détection layout `rendition:layout` pour fixed-layout).
  - Comics (CBZ/CBR/CBT/CB7) : via `comicapi` (`ComicInfo.xml` CIX & `ComicBookInfo` CBI) ou repli `zipfile`/`rarfile`/`tarfile`/`py7zr` pour extraire la première image comme couverture.
  - Audio : via `mutagen` (ID3 pour MP3/WAV/AIFF, Vorbis/FLAC comments + `METADATA_BLOCK_PICTURE` pour OGG/FLAC/OPUS, AAC, ASF/WMA, atomes MP4 `©nam`/`©ART`/`©alb`/`covr` pour MP4/M4A/M4B).
  - PDF : via `pypdf` + ImageMagick (`Wand`) pour extraire la page 1 en couverture.
  - FB2 : parsing XML natif (`cps/fb2.py`).

### 3.2 Conversion Automatique & Manuelle
- **Conversion unitaire manuelle** (`cps/tasks/convert.py`, `cps/editbooks.py`) — **[Socle CW]** :
  - Convertit un livre de format A vers format B dans la page d'édition ou à la volée avant Send-to-eReader.
  - Utilise `ebook-convert` (avec arguments personnalisables `config_calibre`, injection `--from-opf` + `--cover` si `config_embed_metadata`) ou `kepubify -o ... -i` pour `EPUB → KEPUB`.
  - Supprime l'entrée `KoboSyncedBooks` si création d'un nouveau `EPUB`/`KEPUB` afin de déclencher la resynchronisation Kobo.
- **Auto-Convert à l'ingest** (`scripts/ingest_processor.py`) — **[Ajout CWA]** :
  - Formats cibles configurables (`auto_convert_target_format`) : `epub` (défaut), `azw3`, `kepub`, `mobi`, `pdf`.
  - Listes d'exclusions indépendantes : `auto_ingest_ignored_formats` (ne pas importer), `auto_convert_ignored_formats` (importer sans convertir), `auto_convert_retained_formats` (conserver le format source aux côtés du format converti).
  - Pipeline `kepub` en 2 étapes : format non-EPUB → EPUB via `ebook-convert`, puis EPUB → KEPUB via `kepubify --inplace --calibre`.
  - Support de la conversion d'audiobooks M4B/M4A/MP4 via `scripts/audiobook.py` (extraction métadonnées `mutagen` + import Calibre).
- **Convert Library — Conversion massive de toute la bibliothèque** (`scripts/convert_library.py`, `cps/cwa_functions.py`, `cps/tasks/ops.py`) — **[Ajout CWA]** :
  - Liste les livres via `calibredb list --for-machine`, identifie ceux qui ne possèdent pas le format cible, choisit la meilleure source selon une `hierarchy_of_success` prédéfinie, convertit via `ebook-convert` / `kepubify`, ajoute le format avec `calibredb add_format`, exécute optionnellement l'EPUB Fixer, et sauvegarde les originaux si `auto_backup_conversions`.
  - Accessible depuis `/cwa-convert-library` avec streaming temps réel des logs (`/convert-library-status`), annulation par fichier trigger `.kill_convert_library_trigger`, planification différée (0 à 60 min persistée dans `cwa_scheduled_jobs`), archivage du log dans `/config/log_archive`, et suivi dans l'UI Tasks via `TaskConvertLibraryRun`.

### 3.3 Kindle EPUB Fixer 2.0 — **[Ajout CWA]**
Implémenté dans `scripts/kindle_epub_fixer.py` (portage Python enrichi de `innocenat/kindle-epub-fix`), lancé automatiquement après ingest/conversion vers EPUB (si `kindle_epub_fixer=1`), manuellement sur toute la bibliothèque (`/cwa-epub-fixer`, `TaskEpubFixerRun`), sur un **livre unique** (`/cwa-epub-fixer/run-book`), ou en CLI (`kindle-epub-fixer -i/-a/-l/-s`) :
- **Pipeline actif exécuté dans `EPUBFixer.process()`** :
  1. Sauvegarde préalable vers `/config/processed_books/fixed_originals/` (si `auto_backup_epub_fixes`).
  2. Détection d'encodage multicouche (`BOM` → déclaration XML → `<meta charset>` HTML → `charset-normalizer` → `chardet`) avec seuil de confiance `0.7` (ou `0.4` en mode agressif `kindle_epub_fixer_aggressive`), conversion propre en UTF-8 (ou préservation UTF-16 déclaré) et mise à jour des déclarations `<?xml version="1.0" encoding="..."?>` / `<meta charset>`.
  3. `fix_body_id_link()` : résout les hyperliens brisés pointant vers `<body id="...">` dans les fichiers HTML/XHTML/NCX.
  4. `fix_container_xml()` : supprime les déclarations XML dupliquées dans `META-INF/container.xml` avec validation DOM `minidom`.
  5. `fix_book_language()` : normalise les codes `<dc:language>` selon la liste blanche ISO 639-1 / 639-2 acceptée par Amazon Send-to-Kindle (supprime les sous-codes régionaux type `de-DE → de`, préserve les balises valides hors liste Amazon, et en cas de balise manquante/corrompue tente de récupérer la langue depuis `metadata.db` avant repli sur `en`). Remplacement par regex pour ne pas réordonner les attributs XML.
  6. `fix_stray_img()` : supprime les balises `<img>` sans `src` ou à `src=""` (regex en mode normal, DOM `minidom` en mode agressif).
  7. Recalcule le checksum partiel MD5 KOReader si le fichier a été modifié, et journalise dans `cwa.db` (`epub_fixes`).
- **Méthodes complémentaires présentes dans la classe `EPUBFixer`** (non appelées par défaut dans `process()` mais implémentées dans `scripts/kindle_epub_fixer.py`) : `strip_embedded_fonts()`, `remove_javascript()`, `validate_images()` (détection magic bytes, SVG/WebP, >2 Mo, >40 Mo), `validate_css()` (accolades, `@import`, avertissements `position: fixed/absolute`, `@media`), `strip_amazon_identifiers()` (suppression ASIN/MOBI-ASIN/métadonnées `calibre:*`).
- **Réparation EPUB à la volée pour le lecteur web** (`cps/web.py` `_repair_epub_container_if_needed`) — **[Ajout CWA]** : nettoie les déclarations XML dupliquées de `META-INF/container.xml` vers un cache `/config/epub_fixes/<id>_<mtime>.epub` lors de l'ouverture dans le lecteur web EPUB/KEPUB.

### 3.4 Cover & Metadata Enforcement — **[Ajout CWA]**
Implémenté dans `scripts/cover_enforcer.py` + service `metadata-change-detector` + hooks `cps/editbooks.py` :
- **Principe** : Calibre-Web seul ne met à jour que `metadata.db` sans réécrire les fichiers EPUB/AZW3. Dans CWA, chaque modification de métadonnées ou couverture dans l'UI écrit un fichier JSON dans `/app/calibre-web-automated/metadata_change_logs/<ts>-<book_id>.json`.
- **Exécution** : `metadata-change-detector` (sous `abc`) déclenche `cover_enforcer.py --log <fichier>` :
  1. Coalesce plusieurs logs en attente pour un même `book_id` afin d'éviter les traitements redondants.
  2. Exporte le `metadata.opf` à jour via `calibredb export` (3 tentatives avec backoff exponentiel) et le copie dans le répertoire du livre.
  3. Applique **`ebook-polish -c cover.jpg -o metadata.opf -U <file> <file>`** sur les formats **EPUB et AZW3** (ce qui embarque la couverture, les métadonnées OPF **et met à niveau EPUB2 → EPUB3**).
  4. Recalcule et enregistre le nouveau checksum partiel MD5 KOReader.
  5. Enregistre l'opération dans `cwa_enforcement`.
- **Mode CLI `cover-enforcer`** (alias shell installé par `scripts/setup-cwa.sh`) : supporte `--dir`, `-all` (forcer toute la bibliothèque), `-list`, `-history`, `-paths`, `-v` (verbeux).

### 3.5 Détection Intelligente, Résolution Automatique des Doublons & Fusion
- **Fusion & échange manuels** (`cps/editbooks.py`) — **[Socle CW + Amélioration CWA]** :
  - `/ajax/simulatemerge` & `/ajax/mergebooks` : fusionne plusieurs livres (déplace les formats manquants dans le livre cible puis supprime les sources ; CWA déclenche un rafraîchissement du cache de doublons).
  - `/ajax/xchange` : permute Auteur ↔ Titre sur la sélection (utile pour fichiers mal nommés).
- **Smart Duplicate Detection & Auto-Resolution** (`cps/duplicates.py`, `cps/duplicate_index.py`, `cps/tasks/duplicate_scan.py`) — **[Ajout CWA v4]** :
  - **Critères configurables** : titre (avec normalisation intelligente retirant articles, ponctuation et préfixes `"Auteur, "`), auteur, langue (évite de confondre des traductions), série, éditeur, format.
  - **3 moteurs de scan** : `hybrid` (défaut : préfiltrage SQL + regroupement Python), `python`, `sql` (expérimental).
  - **Index persistant & scan incrémental** : stocke les clés normalisées dans `cwa_duplicate_book_keys` avec empreinte des critères (`criteria_fingerprint`). Les scans post-import sont débouncés (`duplicate_scan_debounce_seconds`, 5-600s) et incrémentaux (jusqu'à `MAX_INCREMENTAL_BOOK_IDS=1000`, au-delà passage en `scan_pending` pour scan complet manuel ou cron `duplicate_scan_cron`).
  - **6 stratégies de résolution automatique ou manuelle** :
    1. `newest` (garder le plus récent)
    2. `oldest` (garder le plus ancien)
    3. `merge` (copier tous les formats manquants dans le livre conservé avant suppression des doublons)
    4. `highest_quality_format` (score pondéré JSON personnalisable, ex. EPUB=100, KEPUB=95, AZW3=90, MOBI=70, PDF=50, DOCX=10)
    5. `most_metadata` (score de complétude des métadonnées pondéré)
    6. `largest_file_size` (plus gros fichier)
  - **Sécurité & UI** : prévisualisation *dry-run* (`/duplicates/preview-resolution`), exécution unitaire ou batch (`/duplicates/execute-resolution`), sauvegarde automatique des fichiers supprimés dans `/config/processed_books/duplicate_resolutions/`, vérification d'espace disque minimal (2 Go pour `merge`, 0,5 Go sinon), cooldown configurable pour l'auto-résolution (`duplicate_auto_resolve_cooldown_minutes`), annulation automatique des tâches et auto-sends en attente pour les livres supprimés (`WorkerThread.cancel_tasks_for_book`), masquage par utilisateur (`DismissedDuplicateGroup`), journal d'audit (`cwa_duplicate_resolutions`).

---

## 4. Ingestion, Scan, Surveillance & Import

### 4.1 Auto-Ingest Service — Surveillance de dossier **[Ajout CWA]**
Implémenté par `root/etc/s6-overlay/s6-rc.d/cwa-ingest-service/run` + `scripts/ingest_processor.py` :
- **Dossier surveillé** : `/cwa-book-ingest` (configurable dans `/app/calibre-web-automated/dirs.json`), surveillance récursive (`-r`).
- **Modes de surveillance** : `inotifywait -m -r -e close_write -e moved_to` par défaut, avec bascule automatique sur `scripts/watch_fallback.py` (polling toutes les 5s) si `NETWORK_SHARE_MODE=true`, `CWA_WATCH_MODE=poll`, Docker Desktop / WSL2 / LinuxKit, ou erreur `inotify` (`ENOSPC`).
- **Rattrapage au démarrage** : `list_existing_ingest_files()` balaie au boot les fichiers déjà présents dans `/cwa-book-ingest` (du plus ancien au plus récent) afin d'importer les livres déposés pendant un arrêt.
- **Anti-doublon d'événements & stabilité** :
  - Ignore les extensions temporaires (`*.crdownload`, `*.download`, `*.part`, `*.uploading`, `*.temp`) et nettoie périodiquement les fichiers temporaires obsolètes (`ingest_stale_temp_minutes`, `ingest_stale_temp_interval`).
  - Marqueurs en cours `/tmp/cwa_ingest_processing/*.processing` et déduplication récente `/tmp/cwa_ingest_recent/*.recent` (TTL 120s).
  - Vérification de stabilité de taille + test `lsof -F f` dans `ingest_processor.py` jusqu'à libération du fichier, borné par `ingest_timeout_minutes` (5-120 min, défaut 15 min) + *safety timeout* bash de `3×` (en cas de timeout critique, copie dans `/config/processed_books/failed/` et suppression de la source).
  - File de retry persistante `/config/cwa_ingest_retry_queue` (max 50 entrées) si `ingest_processor.py` retourne le code `2` (verrou `fcntl.flock` occupé).
  - Suivi de statut temps réel dans `/config/cwa_ingest_status` (`idle`, `processing`, `queued`, `completed`, `error`, `safety_timeout`).
- **Pipeline complet de `scripts/ingest_processor.py`** :
  1. Verrou inter-processus `ProcessLock` (`fcntl.flock` + nettoyage des verrous à PID mort).
  2. Troncature sécurisée des noms de fichiers > 150 caractères.
  3. Détection de manifeste sidecar `<fichier>.cwa.json` (généré par l'upload de format supplémentaire dans l'UI : `{"action": "add_format", "book_id": ...}`, renommé `.cwa.failed.json` en cas d'échec).
  4. Filtrage des formats ignorés (`auto_ingest_ignored_formats`).
  5. Conversion optionnelle (`auto_convert`) + EPUB Fixer (`kindle_epub_fixer`) + sauvegarde de l'original (`auto_backup_imports`, `auto_backup_conversions`) dans `/config/processed_books/{imported,converted,fixed_originals,failed}`.
  6. Import dans Calibre via `calibredb add` avec option `auto_ingest_automerge` (`ignore`, `overwrite`, `new_record` par défaut) ou `calibredb add_format` si manifeste sidecar.
  7. Normalisation des horodatages en **UTC** (en mode `overwrite`, met à jour `books.timestamp = last_modified` pour faire remonter le livre dans *Recently Added*).
  8. Journalisation dans `cwa_import`, marquage du batch *dirty* (`/config/cwa_ingest_batch_dirty`) → déclenche après 5s de calme (`post_batch_follow_up_loop`) une reconnexion DB unique (`/cwa-internal/reconnect-db`), l'invalidation du cache de doublons et un scan incrémental débouncé.
  9. Synchronisation Google Drive si activée.
  10. **Auto-Metadata Fetch** (si `auto_metadata_fetch_enabled=1`).
  11. **Auto-Send to eReader** (avec routage par sous-dossier utilisateur : déposer dans `/cwa-book-ingest/<username>/livre.epub` envoie au profil de `<username>`, ou à tous les utilisateurs avec `auto_send_enabled=1`, avec délai configurable 1-60 min persisté dans `cwa_scheduled_jobs`).
  12. Calcul du checksum partiel MD5 KOReader (si activé).
  13. Ajustement `chown abc:abc` (sauf `NETWORK_SHARE_MODE`), suppression du fichier source et purge des sous-dossiers vides.

### 4.2 Upload Web (Routing unifié vers l'ingest)
- **[Socle CW → Refonte CWA]** dans `cps/editbooks.py` (`/upload`) :
  - Upload multi-fichiers depuis la barre de navigation ou la page d'édition d'un livre (`Upload Format`).
  - Au lieu d'importer directement dans Calibre via Python comme CW stock, CWA écrit atomiquement les fichiers dans `/cwa-book-ingest/*.uploading` puis fait un `os.replace()` vers le nom final (avec validation MIME + extension), ce qui fait passer **100% des uploads web par le pipeline automatisé** (conversion, EPUB Fixer, Auto-Metadata, Auto-Send, Checksums).
  - Pour un ajout de format à un livre existant, écrit également le manifeste sidecar `.cwa.json`.

### 4.3 Auto-Library, Auto-Zipper & Google Drive Sync
- **Auto-Library (`scripts/auto_library.py`)** — **[Ajout CWA]** : au démarrage, cherche récursivement `metadata.db` dans `/calibre-library` (ignore `-wal`/`-shm`/`-journal`), monte automatiquement la base la plus volumineuse si plusieurs existent, ou copie une bibliothèque vide (`empty_library/metadata.db`) si aucune n'existe, et synchronise `dirs.json` et `app.db`.
- **Auto-Zipper (`scripts/auto_zip.py`)** — **[Ajout CWA]** : daemon exécuté quotidiennement à 23h59 (`TZ`), compresse les backups du jour de `/config/processed_books/{converted,failed,imported,fixed_originals}` en archives `YYYY-MM-DD-<type>.zip` et supprime les fichiers bruts.
- **Google Drive Sync** (`cps/gdrive.py`, `cps/gdriveutils.py`, `cwa-wiki/Using-Google-Drive-integration.md`) — **[Socle CW]** : permet d'héberger toute la bibliothèque Calibre sur Google Drive via `PyDrive2` (`client_secrets.json`), avec watch webhook Google Drive (`/gdrive/watch/subscribe`, `/gdrive/watch/revoke`, `/gdrive/callback`), synchronisation bidirectionnelle de `metadata.db` et téléchargement à la demande des fichiers/couvertures.

---

## 5. Acquisition, Veille & Automatisation (*arr / Recherche / Requêtes)

- **Acquisition native / Indexeurs Torznab-Newznab / Clients de téléchargement** : **Non supporté nativement** dans le code source de CWA (aucun client torrent/usenet, aucun indexeur *arr, aucun système interne de requêtes/souhaits de livres).
- **Écosystème affilié documenté** (`README.md`, `changelogs/V4/v4.0.0/V4.0.0_changelog.md`) — **[Écosystème CWA]** :
  - **Shelfmark** (anciennement *Calibre-Web Automated Book Downloader*, `calibrain/shelfmark`) : compagnon Docker officiel dédié à la recherche et au téléchargement de livres, conçu pour déposer directement les fichiers téléchargés dans le volume partagé `/cwa-book-ingest` de CWA.
  - Le dossier surveillé `/cwa-book-ingest` (avec support sous-dossiers par utilisateur et détection de fichiers en cours de téléchargement `*.crdownload`/`*.part`) sert de point d'intégration universel pour Readarr, LazyLibrarian, Shelfmark ou tout téléchargeur externe.
  - Note interne dans `changelogs/V4/v4.0.0/V4.0.0_changelog.md` (ligne 533) : mention en roadmap d'une future intégration MyAnonamouse ("🐁") non présente dans le code v4.0.8.

---

## 6. Métadonnées & Enrichissement Externe

### 6.1 Fournisseurs de Métadonnées (`cps/metadata_provider/`, 12 providers)
Orchestrés par `cps/search_metadata.py` (chargement dynamique de toutes les sous-classes de `Metadata`, exécution concurrente via `ThreadPoolExecutor` sur `/metadata/search`, activation globale persistée dans `cwa_settings.metadata_providers_enabled` et sélection par utilisateur) :

| Provider (`__id__`) | Fichier | Origine | Mécanisme / API | Spécificités |
|---|---|---|---|---|
| **Google Books** (`google`) | `google.py` | **[Socle CW]** | API REST `googleapis.com/books/v1/volumes` | Titre, auteurs, description, éditeur, date, ISBN-13/10, couverture, tags, langue |
| **Amazon.com** (`amazon`) | `amazon.py` | **[Socle CW + Fix CWA]** | Web scraping `amazon.com/s` (BeautifulSoup/lxml) | Scraping résultats + fiches livres, ASIN |
| **Amazon.co.jp** (`amazonjp`) | `amazonjp.py` | **[Ajout CWA]** | Web scraping `amazon.co.jp` | Spécialisé livres & mangas japonais |
| **ComicVine** (`comicvine`) | `comicvine.py` | **[Socle CW]** | API REST `comicvine.gamespot.com/api/search` | BD, comics, numéros de série |
| **Deutsche Nationalbibliothek** (`dnb`) | `dnb.py` | **[Ajout CWA]** | API SRU MARC21-XML `services.dnb.de/sru/dnb` | 715 lignes ; catalogue germanophone complet, couvertures MVB par ISBN, séries, sujets GND |
| **Douban 豆瓣** (`douban`) | `douban.py` | **[Socle CW]** | API/scraping `book.douban.com` | Livres sinophones, notes Douban, ISBN |
| **Hardcover** (`hardcover`) | `hardcover.py` | **[Ajout CWA]** | API GraphQL `api.hardcover.app/v1/graphql` | 557 lignes ; recherche livres (`SearchBooks`) **et recherche d'éditions** via préfixe `hardcover-id:<id>` (`BookEditions`), scoring de confiance par similarité Levenshtein/auteurs/ISBN/série/éditeur/année (`cps/utils/text_similarity.py`), jeton utilisateur ou global `HARDCOVER_TOKEN` |
| **IBDb** (`ibdb`) | `ibdb.py` | **[Ajout CWA]** | API REST `ibdb.dev/api/search` | Internet Book Database |
| **Kobo Books** (`kobo`) | `kobo.py` | **[Ajout CWA]** | Web scraping `kobo.com` via `curl_cffi` (`impersonate="chrome120"`) | 1325 lignes ; multi-pays/multi-langues, anti-bot Chrome TLS fingerprint, rate-limit 500ms, extraction séries/synopsis/couvertures HD |
| **LitRes** (`litres`) | `litres.py` | **[Ajout CWA]** | API REST `api.litres.ru/foundation/api/search` & `/arts/{id}` | 401 lignes ; catalogue russophone (livres/audio) |
| **LubimyCzytac.pl** (`lubimyczytac`) | `lubimyczytac.py` | **[Socle CW]** | Web scraping `lubimyczytac.pl` | Catalogue polonais |
| **Google Scholar** (`googlescholar`) | `scholar.py` | **[Socle CW]** | Bibliothèque `scholarly` | Articles scientifiques et ouvrages académiques |

*(Note : OpenLibrary n'est pas présent comme provider dans `cps/metadata_provider/` dans cette version.)*

### 6.2 Auto-Fetch Metadata à l'Ingest — **[Ajout CWA]**
Implémenté dans `cps/metadata_helper.py` et `cps/auto_metadata.py` (`cwa-wiki/Auto-Metadata-Fetch-System.md`) :
- Déclenché automatiquement à la fin de l'ingestion si `auto_metadata_fetch_enabled=1` (contrôle administrateur dans CWA Settings).
- **Hiérarchie configurable** (`metadata_provider_hierarchy` JSON, ex. `["google","douban","dnb","ibdb","comicvine"]`) + activation/désactivation globale par provider (`metadata_providers_enabled`), timeout 15s/provider, fallback séquentiel jusqu'au premier résultat.
- **Sélection granulaire par champ** (9 booléens indépendants dans `cwa_settings`) : `title`, `authors`, `description`, `publisher`, `tags`, `series` (+ `series_index`), `published_date`, `rating`, `identifiers`, `cover`.
- **Mode Smart Application** (`auto_metadata_smart_application`) : si activé, ne remplace titre/description que si la nouvelle valeur est plus longue, n'écrase l'éditeur que s'il était vide ; sinon applique directement les valeurs du provider prioritaire. *(Note code : dans `cps/metadata_helper.py` lignes 289-295, l'application automatique de la couverture contient un `pass` / TODO en mode normal et smart).*

### 6.3 Auto-Fetch Hardcover IDs & File de Révision — **[Ajout CWA]**
Implémenté dans `cps/tasks/auto_hardcover_id.py`, `cps/admin.py`, `cps/templates/hardcover_review_matches.html` :
- Tâche planifiable (`hourly`, `2hours`, `4hours`, `6hours`, `12hours`, `daily`, `weekly`, `monthly`, jour/heure configurables) ou manuelle (`/hardcover_auto_fetch`).
- Recherche tous les livres dépourvus d'identifiants `hardcover-id`/`hardcover-slug`/`hardcover-edition` (limite sécurité 10 000/lot), par lots (`hardcover_auto_fetch_batch_size`, défaut 50) avec délai rate-limit (`hardcover_auto_fetch_rate_limit`, défaut 5s) et backoff exponentiel jusqu'à 60s (arrêt après 5 erreurs consécutives pour protéger la clé API).
- Calcule un score de confiance multi-critères (`Hardcover.calculate_confidence_score` : titre, auteurs, ISBN, série, éditeur, année) :
  - Score `>= hardcover_auto_fetch_min_confidence` (défaut `0.85`) : application automatique des identifiants `hardcover-id`, `hardcover-slug`, `hardcover-edition`.
  - Score inférieur : mise en file d'attente dans `HardcoverMatchQueue` (top 5 candidats sauvegardés) pour revue manuelle dans `/admin/hardcover_review_matches` (validation d'un candidat, rejet unitaire, ou rejet massif).
- Statistiques de lots persistées dans `hardcover_auto_fetch_stats`.

### 6.4 Édition Unitaire, Bulk, Colonnes Personnalisées & Couvertures
- **Édition unitaire** (`cps/editbooks.py`, `cps/templates/book_edit.html`, `cps/static/js/get_meta.js`) — **[Socle CW + Améliorations CWA]** :
  - Édition de tous les champs Calibre : titre, `title_sort`, auteurs (séparés par `&`), `author_sort`, description HTML (éditeur WYSIWYG TinyMCE), tags, série + index flottant, note (0-5 étoiles), éditeur, date de publication, langues, identifiants clés/valeurs arbitraires, toutes les colonnes personnalisées Calibre (`text`, `int`, `float`, `bool`, `rating`, `enumeration`, `datetime`, `comments`).
  - **[Amélioration CWA]** Modale *Fetch Metadata* avec **cases à cocher sélectives mémorisées dans `localStorage`** (`cwa.metaSelection`) permettant de choisir quels champs écraser, plus bouton **« Editions »** sur les résultats Hardcover pour explorer toutes les éditions d'un même livre (`hardcover-id:<id>`).
  - **[Amélioration CWA]** Sur la fiche détail (`cps/templates/detail.html`) : édition inline immédiate des étoiles de notation, ajout/suppression de tags en puces, ajout/retrait d'étagères en puces, copie du UUID en un clic.
  - **[Ajout CWA]** Cases de blacklist Hardcover (progression / annotations) directement sur la page d'édition (`book_edit.html`).
  - Déclenche automatiquement le renommage physique des dossiers/fichiers Calibre lors d'un changement d'auteur ou de titre, marque `metadata_dirtied`, et écrit un log JSON dans `metadata_change_logs/` pour **Cover & Metadata Enforcement**.
- **Édition en masse (Bulk) & Inline** (`cps/editbooks.py`, `cps/templates/book_table.html`) — **[Socle CW + Amélioration CWA]** :
  - Édition inline par cellule dans *Books List* (`x-editable` + `wysihtml5`) pour titre, tris, auteurs, tags, série, index, langues, éditeurs, commentaires, lu/archivé, et colonnes personnalisées.
  - Modale *Edit Metadata* sur sélection multiple (multi-valeurs séparées par virgules pour auteurs, tags, langues, éditeurs), mise à jour automatique optionnelle de `title_sort` / `author_sort`.
- **Gestion des couvertures** (`cps/helper.py`, `cps/cover.py`, `cps/tasks/thumbnail.py`) — **[Socle CW + Améliorations CWA]** :
  - Upload local (`.jpg`, `.jpeg`, `.png`, `.webp`) ou téléchargement par URL protégé contre SSRF via `cw_advocate` avec limite configurable `cover_download_max_mb` (1-200 Mo, défaut 15 Mo, surchargeable par `CWA_COVER_DOWNLOAD_MAX_BYTES`).
  - **Thumbnail System 2.0** **[Ajout CWA]** : conversion et mise en cache WebP/JPEG multi-résolutions (`OG`, `SM`, `MD`, `LG`) avec nommage déterministe (`book_<id>_r<res>.jpg`), génération de mosaïques 4 couvertures pour les séries (`TaskGenerateSeriesThumbnails`), migration automatique (`cps/tasks/thumbnail_migration.py`), et régénération immédiate à chaque changement de couverture.

---

## 7. Bibliothèques, Organisation, Collections & Étagères

### 7.1 Étagères Classiques (Shelves) — **[Socle CW + Ajouts CWA]**
Implémentées dans `cps/shelf.py`, `cps/templates/shelf.html`, `shelf_edit.html`, `shelf_order.html` :
- Création d'étagères **privées** (par utilisateur) ou **publiques** (nécessite `ROLE_EDIT_SHELFS`).
- Ajout/retrait unitaire (depuis la fiche détail ou la liste) et en masse (depuis la table *Books List*).
- **Réordonnancement manuel** des livres dans une étagère (`/shelf/order/<id>`, persisté dans `BookShelf.order`).
- Synchronisation sélective vers Kobo (`Shelf.kobo_sync`), téléchargement de la liste des livres (`/shelf/down/<id>`), et **[Ajout CWA]** exposition granulaire dans OPDS (`OPDSShelfExposure`).

### 7.2 Magic Shelves (Étagères Dynamiques par Règles) — **[Ajout CWA v4]**
Implémentées dans `cps/magic_shelf.py`, `cps/web.py`, `cps/templates/magic_shelf_edit.html` (`cwa-wiki/Magic-Shelves.md`) :
- **Moteur de règles récursif** : groupes imbriqués `AND` / `OR` construits via une interface visuelle (`jQuery QueryBuilder`) avec aperçu temps réel (`/magicshelf/preview`).
- **15 champs filtrables** :
  - `title`, `author`, `tag`, `series`, `publisher`, `language`, `comments`
  - `rating`, `series_index`
  - `pubdate`, `timestamp` (date d'ajout), `last_modified`
  - `has_cover` (booléen)
  - `read_status` (non lu / en cours / terminé par utilisateur)
  - `hardcover_id` (présence/valeur d'identifiant Hardcover)
- **Opérateurs riches** : égal, différent, contient, ne contient pas, commence par, finit par, vide / non vide, comparaisons numériques (`<`, `<=`, `>`, `>=`), plages de dates absolues (`YYYY-MM-DD`) **et relatives en jours** (`older_than`, `newer_than`), négations de relations SQLAlchemy (`.any()` inversé).
- **5 templates système pré-installés** (auto-créés pour les nouveaux utilisateurs, masquables par utilisateur via `HiddenMagicShelfTemplate`) :
  - *Recently Added*, *Highly Rated*, *Currently Reading*, *Yet to Read*, *Recent Publications* (plus création libre de *No Cover*, *Incomplete Series*, etc.).
- **Gestion avancée** :
  - Sélecteur d'icône emoji personnalisé, visibilité publique/privée, duplication d'étagère (`/magicshelf/duplicate/<id>`).
  - **9 modes de tri** de la liste des Magic Shelves dans la barre latérale : `manual`, `name_asc/desc`, `book_count_asc/desc`, `created_asc/desc`, `modified_asc/desc`.
  - **Cache à 2 niveaux** : compteurs en session (TTL 5 min) + table `magic_shelf_cache` (TTL 30 min, invalidation automatique à minuit UTC pour les règles relatives de date et lors des modifications catalogue).
  - **Intégration Kobo & OPDS** : synchronisation en tant que collections/tags Kobo (`MagicShelf.kobo_sync` + `config_kobo_sync_magic_shelves`) et exposition en flux OPDS (`/opds/magicshelfindex`, `/opds/magicshelf/<id>`, `OPDSMagicShelfExposure`).

### 7.3 Taxonomies, Séries & Bibliothèques Virtuelles
- **Taxonomies natives Calibre** (`cps/web.py`) — **[Socle CW]** : Auteurs (avec fiche dédiée `author.html` + bio/autres livres Goodreads si configuré), Séries (avec mosaïques de couvertures), Catégories/Tags, Éditeurs, Langues, Notes, Formats de fichiers, et Colonnes personnalisées Calibre navigables.
- **Bibliothèques virtuelles / Restrictions d'accès** (`cps/db.py` `common_filters`, `cps/admin.py`) — **[Socle CW]** :
  - Pas de multi-bibliothèques `metadata.db` simultanées (une seule base `metadata.db` active par instance), mais émulation de bibliothèques virtuelles par utilisateur ou globalement via **restrictions d'inclusion/exclusion** (`allowed_tags`, `denied_tags`, `allowed_column_value`, `denied_column_value` sur une colonne personnalisée choisie via `config_restricted_column`) et filtrage par langue par défaut (`default_language`).

---

## 8. Navigation, Découverte, Recherche & Filtrage

### 8.1 Vues de Navigation (`cps/web.py`, `cps/render_template.py`)
Toutes paginées (`config_books_per_page`), avec mémorisation par utilisateur de l'ordre de tri par vue (`view_settings`, paramètre `sort_param='stored'`) :
- **Books / Recently Added** (`/`, tri par date d'ajout, titre, auteur, date de publication, série) — **[Socle CW + Optimisations SQL CWA]**.
- **Hot Books** (`/hot`) : livres les plus téléchargés — **[Socle CW + refonte anti-N+1 CWA pour 50k+ livres]**.
- **Top Rated Books** (`/rated`) : livres les mieux notés.
- **Discover / Random Books** (`/discover`) : sélection aléatoire + bandeau *Random Books* configurable (`config_random_books`) en haut de page.
- **Read Books / Unread Books** (`/read`, `/unread`) : filtrage sur `ReadBook` (par utilisateur).
- **Downloaded Books** (`/download`) : historique personnel (ou multi-utilisateurs pour les admins via `web.download_list`).
- **Archived Books** (`/archived`) : livres archivés par l'utilisateur (`ArchivedBook`).
- **Vues d'index alphabétiques / listes** (`cps/templates/list.html`, `grid.html`) : Categories/Tags, Series (grille avec miniatures mosaïques), Authors, Publishers, Languages, Ratings, File Formats, Custom Columns, Shelves, Magic Shelves **[Ajout CWA]**, et **Duplicates** **[Ajout CWA]**.
- **Tris disponibles** (`cps/web.py`) : `new` (date ajout desc), `old` (asc), `abc` (titre A-Z), `zyx` (Z-A), `authaz`/`authza`, `pubnew`/`pubold`, `seriesasc`/`seriesdesc`, `hotdesc`/`hotasc`, `stored`.

### 8.2 Recherche Simple, Avancée & Filtrage
- **Recherche simple** (`cps/search.py` `/search`) — **[Socle CW]** :
  - Recherche insensible à la casse et aux accents (via `unidecode` / UDF `lower`) dans titres, auteurs, tags, séries, éditeurs, commentaires, identifiants et colonnes personnalisées texte.
  - Autocomplétion live (`/get_authors_json`, `/get_tags_json`, `/get_series_json`, `/get_publishers_json`, `/get_languages_json`).
- **Recherche avancée combinée** (`cps/search.py` `/advsearch`, `cps/templates/search_form.html`) — **[Socle CW + Refactor performance CWA]** :
  - Critères combinables : Titre, Auteur, Éditeur, Date de publication (de / à), Tags **à inclure** ET Tags **à exclure**, Séries à inclure/exclure, Langues à inclure/exclure, Note min/max, Extensions/Formats, Commentaires, et toutes les Colonnes personnalisées Calibre.
  - **[Amélioration CWA]** Pagination SQL directe ne chargeant que la page courante (au lieu de charger tous les résultats en RAM).
  - **[Ajout CWA]** Enregistrement de chaque recherche dans `cwa_user_activity` (`SEARCH`) pour le calcul du *Search Success Rate*.

### 8.3 Vue Table *Books List* (Power User) — **[Socle CW + Améliorations CWA]**
Implémentée dans `cps/templates/book_table.html`, `cps/static/js/table.js`, `cps/web.py` (`/ajax/listbooks`) :
- Tableau Bootstrap-Table paginé côté serveur avec recherche rapide, tri par colonne, sélecteur de colonnes visibles persisté par utilisateur (`view_settings['table_column_visibility']`).
- Édition inline cellule par cellule (texte, nombres, select enum, WYSIWYG commentaires, cases lu/archivé/bool).
- **[Améliorations CWA]** Boutons **Select All / Clear All** et sélection de plages par **Shift+Clic** sur les cases à cocher.
- **Actions en lot (Bulk)** : Merge, Edit Metadata, Archive, Unarchive, Mark as Read, Mark as Unread, Delete, Add to Shelf, Exchange Author & Title.
- Masquée automatiquement sur navigateurs e-ink (`simple = True` pour Kindle/Tolino/Kobo/Bookeen).

---

## 9. Lecteur Ebook / PDF / Comics Intégré

Routes servies par `cps/web.py` (`/read/<book_id>/<book_format>`) protégées par le rôle `ROLE_VIEWER` :

### 9.1 Lecteur EPUB / KEPUB (`cps/templates/read.html`, `cps/static/js/reading/epub.js`, `epub-progress.js`)
- **Moteur** : **[Socle CW]** `epub.js` (`epub.min.js`, `jszip_epub.min.js`, `reader.min.js`) + `screenfull.min.js`.
- **Navigation & Ergonomie** : Table des matières (TOC) latérale, flèches précédent/suivant, glissement tactile (*swipe* gauche/droite avec gestion automatique des livres **RTL**), mode plein écran, indicateur de progression en `%` temps réel (`epub-progress.js` générant `epub.locations`).
- **Options de personnalisation** (sauvegardées en `localStorage`) :
  - **4 thèmes** : *Light*, *Dark* (`#202124`), *Sepia* (`#ece1ca`), *Black* (OLED `#000`).
  - **Taille de police** : curseur de `75%` à `200%` par pas de `25%`.
  - **Polices** : *Default*, *Yahei*, *SimSun*, *KaiTi*, *Arial*.
  - **Mise en page (Spread)** : *Two columns* (double page) ou *One column* (simple colonne).
  - **Reflow** : case à cocher *Reflow text when sidebars are open*.
- **Marque-pages & Progression** :
  - **[Socle CW]** 1 marque-page CFI serveur par livre/format/utilisateur (`Bookmark`, `POST /bookmark/<book_id>/<book_format>`), + sauvegarde locale de progression par URL de livre (`localStorage`).
  - **[Ajout CWA]** **Pont KOReader → Lecteur Web** : si aucun marque-page local/serveur n'est présent, `read.html` injecte `kosyncPercent` (issu de `KOSyncProgress`) et `epub-progress.js` positionne automatiquement le lecteur au CFI correspondant au pourcentage KOReader.
  - **[Ajout CWA]** Gestion d'erreurs explicite (EPUB corrompu / DRM) et réparation automatique à la volée de `META-INF/container.xml` côté serveur.
  - *(Note : la recherche dans le texte et les notes/annotations dans le lecteur web sont commentées dans `read.html` — non actives).*

### 9.2 Lecteur PDF (`cps/templates/readpdf.html`) — **[Socle CW]**
- **Moteur** : **Mozilla PDF.js** moderne (ES modules `pdf.mjs`, `pdf.worker.mjs`, `viewer.mjs`) avec support CMap (`/static/cmaps/`), chargement par plages HTTP (`disableRange: false`, `disableAutoFetch: true`).
- **Fonctionnalités complètes PDF.js** :
  - Barre latérale : miniatures de pages, plan/sommaire (*Outline*), pièces jointes, calques (*Layers*).
  - Recherche plein texte dans le PDF (tout surligner, respecter la casse, diacritiques, mots entiers, compteur d'occurrences).
  - Zoom (`Auto`, `Actual Size`, `Page Fit`, `Page Width`, `50%` à `400%`), rotation horaire/anti-horaire, modes de défilement (Page, Vertical, Horizontal, Wrapped), modes double page (None, Odd, Even), outil Main / Sélection texte, Mode Présentation, Propriétés du document, boîte mot de passe PDF chiffré.
  - Outils d'annotation PDF.js côté client (FreeText, Dessin Ink, Tampon image, Alt-Text ; non persistés sur le serveur).
  - Impression et téléchargement conditionnés à `current_user.role_download()`.

### 9.3 Lecteur Comics CBZ / CBR / CBT (`cps/templates/readcbr.html`, `cps/static/js/kthoom.js`) — **[Socle CW]**
- **Moteur** : **kthoom** + décompression côté client (`uncompress.js` supportant ZIP, RAR, TAR).
- **Fonctionnalités** :
  - Barre latérale de miniatures de pages, barre de progression de chargement et de lecture, plein écran.
  - **Sauvegarde de la page courante côté serveur** via `Bookmark` (`/bookmark/<book_id>/<ext>`).
  - **Réglages riches** : Thème (*Light*/*Dark*), Affichage (*Single Page* ou *Long Strip* pour webtoons/manhwa), Mise à l'échelle (*Best*, *Width*, *Height*, *Native*), Rotation (`0°`, `90°`, `180°`, `270°`), Miroir Horizontal/Vertical, Sens de lecture (**Left-to-Right** ou **Right-to-Left** pour mangas), Comportement page suivante (*Reset to Top* / *Remember Position*), affichage/masquage scrollbar.
  - **Raccourcis clavier dédiés** : `←`/`→`, `S` (Single), `O` (Long Strip), `B`/`W`/`H`/`N` (Scale), `R`/`L` (Rotate), `F` (Flip).

### 9.4 Lecteurs TXT & DJVU — **[Socle CW]**
- **Lecteur TXT** (`cps/templates/readtxt.html`, `cps/static/js/reading/txt_reader.js`) : affichage paginé horizontalement dans `<pre>`, navigation clavier (`←`/`→`), clic, molette souris et swipe tactile.
- **Lecteur DJVU** (`cps/templates/readdjvu.html`, `cps/static/js/reading/djvu_reader.js`) : rendu HTML5 client via `djvu_html5`.

---

## 10. Lecteur Audio & Streaming

- **Support présent mais basique** — **[Socle CW + Ajout CWA ingest audiobooks]** :
  - **Formats audio acceptés** : `mp3`, `mp4`, `ogg`, `opus`, `wav`, `flac`, `m4a`, `m4b` (`cps/constants.py` `EXTENSIONS_AUDIO`), avec extraction des métadonnées et pochettes intégrées via `mutagen` (`cps/audio.py`).
  - **[Ajout CWA]** Support d'ingestion automatique pour les audiobooks `m4b`, `m4a`, `mp4` dans `scripts/audiobook.py` et `scripts/ingest_processor.py` (extraction titre/auteur/album/couverture via `mutagen` puis ajout à la bibliothèque Calibre sans tenter de conversion ebook).
  - **Lecteur Web Audio** (`cps/templates/listenmp3.html`, servi sur `/read/<book_id>/<audioformat>`) — **[Socle CW]** :
    - Basé sur **SoundManager 2 (`soundmanager2.js` + `bar-ui.js`)** en mode HTML5 Audio (`useHTML5Audio: true`).
    - Affiche la fiche métadonnées complète du livre (couverture, auteur, série, note, tags, description, statut lu/archivé, étagères) avec une barre audio fixe en bas d'écran : Lecture/Pause, barre de progression/seek, volume, piste précédente/suivante, répétition, tiroir playlist (mono-fichier par livre).
    - **Limitations notables** : pas de streaming HLS/transcodage, pas de chapitrage M4B, pas de vitesse de lecture (0.5x-2x), pas de minuteur de mise en veille (*sleep timer*), pas de reprise de position automatique fiable ni de synchronisation de progression audio (bien que `window.calibre.bookmarkUrl` soit injecté dans le template).

---

## 11. Gestion Podcasts

- **Non supporté**. Aucune gestion de flux RSS podcast, aucun téléchargeur d'épisodes, aucune table ni route dédiée dans l'ensemble du dépôt et du wiki. *(La seule occurrence du mot « podcast » dans tout le code source concerne le filtrage de type de média du provider de métadonnées `cps/metadata_provider/litres.py`.)*

---

## 12. Suivi de Lecture/Écoute, Statistiques & Social/Journal

### 12.1 Suivi de Lecture & Statuts Utilisateur
- **Statuts de lecture par utilisateur** (`ub.ReadBook`, `cps/web.py` `/ajax/toggleread/<book_id>`) — **[Socle CW + Enrichissement CWA]** :
  - 3 états : `STATUS_UNREAD (0)`, `STATUS_FINISHED (1)`, `STATUS_IN_PROGRESS (2)`, avec compteur `times_started_reading` et horodatage `last_time_started_reading`.
  - Mis à jour manuellement (fiche détail, action rapide au survol, bulk dans *Books List*) ou automatiquement via **Kobo ReadingState** et **KOReader KOSync** (`0%` → non lu, `1-98%` → en cours, `>=99%` → terminé).
- **Archivage par utilisateur** (`ub.ArchivedBook`, `/ajax/togglearchived/<book_id>`) — **[Socle CW]** : permet de masquer un livre des vues principales tout en le conservant dans la bibliothèque (et le retire de Kobo si synchronisé). **[Ajout CWA]** Tâche planifiée `TaskCleanArchivedBooks` purgeant les références `archived_book` orphelines (`cps/tasks/database.py`).
- **Progression & Temps de lecture** :
  - Kobo : `KoboBookmark` (`progress_percent`, `location_value`, `location_type`, `content_source_progress_percent`) et `KoboStatistics` (`spent_reading_minutes`, `remaining_time_minutes`).
  - KOReader : `KOSyncProgress` (`progress`, `percentage`, `device`, `device_id`, `timestamp`), affiché sur la fiche détail du livre (`detail.html` : puce *KOReader Progress*).

### 12.2 Centre de Statistiques & Analytique Profonde — **[Ajout CWA v4]**
Complètement reconstruit dans `cps/cwa_functions.py` (`/cwa-stats-show`), `scripts/cwa_db.py` (lignes 884-2557) et `cps/templates/cwa_stats_tabs.html`, `cwa_user_activity.html`, `cwa_library_stats.html`, `cwa_api_stats.html`, `cwa_stats_system.html` (`cwa-wiki/Stats-Activity-Dashboard.md`) :
- **Contrôles globaux** : sélection de plage temporelle (7j, 30j, 90j, 365j, *All Time*, ou dates personnalisées `start_date`/`end_date`), filtre par utilisateur, **export CSV par onglet** (`/cwa-stats-export-csv/<tab>`), endpoint JSON debug.
- **Onglet 1 — Activité Utilisateur (`cwa_user_activity`)** :
  - Chronologie quotidienne des événements (`LOGIN`, `DOWNLOAD`, `READ`, `SEARCH`, `EMAIL`), KPIs globaux (utilisateurs actifs, téléchargements uniques/totaux, lectures, recherches).
  - **Heatmap horaire** (`jour de semaine × heure 0-23`).
  - **Vélocité de lecture** (livres lus par semaine + moyenne mobile).
  - **Répartition par appareil** (détection User-Agent : desktop / tablet / mobile) et **préférences de formats** par utilisateur.
  - **Durée moyenne de session** et histogramme par tranches de 5 min (calcul SQLite `LEAD()` entre `LOGIN`).
  - **Taux de succès de recherche** (*Search Success Rate* : % de recherches suivies d'un `DOWNLOAD` ou `READ` dans les 5 minutes + tendance période précédente).
  - **Activité des étagères** (`SHELF_ADD`, `SHELF_REMOVE`, `MAGIC_SHELF_VIEW`) et sources de découverte.
  - **Top utilisateurs**, **Top livres populaires**, **Recherches récentes**, et **Monitoring sécurité des tentatives de connexion échouées** (`LOGIN_FAILED` groupées par IP et nom d'utilisateur).
- **Onglet 2 — Statistiques Bibliothèque** (requêtes croisées `metadata.db` + `cwa.db`) :
  - Croissance de la bibliothèque dans le temps (`books.timestamp`) + tendance par période.
  - Distribution par **format**, **langue**, **année de publication** (1800-2030), et **notes** (moyenne, répartition 1-5 étoiles, % non notés, tendance).
  - **Plus grandes séries** (nombre de tomes + index max).
  - **Flux de conversion** (données source → cible pour diagramme Sankey).
  - **Livres les plus corrigés** (EPUB Fixer) et **livres les plus enforcés** (Cover/Metadata Enforcer).
- **Onglet 3 — Statistiques API & Écosystème** :
  - Répartition par canal (`Web UI`, `Kobo Sync`, `OPDS Feed`, `Email Delivery`), fréquence par endpoint, heatmap horaire API, et statistiques **Hardcover Auto-Fetch**.
- **Onglet 4 — Journaux & Historiques Système CWA** :
  - Vues complètes paginables/exportables de `cwa_enforcement`, `cwa_import`, `cwa_conversions`, `epub_fixes`, et statistiques de base Calibre-Web stock (`/stats` : compteurs livres/auteurs/tags/séries).

### 12.3 Social & Journal de Lecture
- **Social local** : minimal (étagères publiques partagées, envoi par email à d'autres utilisateurs de l'instance). Pas de commentaires utilisateurs, pas de système d'amis/abonnements ni de critiques multi-utilisateurs internes.
- **Journal externe via Hardcover.app** — **[Ajout CWA]** : synchronisation automatique des statuts (*Want to Read* / *Reading* / *Read*), de la progression en pages et des **surlignages + notes Kobo** en tant qu'entrées de *Reading Journal* (`quote` / `note` taguées `CWA`, `Kobo` et couleur du surlignage) sur Hardcover.app (`cps/services/hardcover.py`, `cps/readingservices.py`).

---

## 13. Synchronisation Liseuses, Protocoles & Écosystème Externe

### 13.1 Kobo Sync API — **[Socle CW + Extensions Majeures CWA]**
Implémentée dans `cps/kobo.py` (1669 lignes), `cps/kobo_auth.py`, `cps/kobo_cover_cache.py`, `cps/readingservices.py`, `cps/services/SyncToken.py` (`cwa-wiki/Kobo-Integration-&-Sync.md`, `KOBO_ANNOTATION_SYNC.md`) :
- **Authentification** : URL d'API unique par utilisateur `/kobo/<auth_token>` (`RemoteAuthToken.token_type=1`, générée/révoquée depuis le profil utilisateur, limitée à 3 req/min sur les échecs). À renseigner dans `api_endpoint` du fichier `.kobo/Kobo/Kobo eReader.conf`.
- **Synchronisation complète (`/v1/library/sync`)** :
  - Pagination par lots (`SYNC_ITEM_LIMIT = 100`) avec en-tête `x-kobo-sync: continue` et jeton `SyncToken` (encodé base64 JSON horodatant livres, archives, états de lecture, tags, suppressions).
  - **Proxy Kobo Store optionnel** (`config_kobo_proxy`) : relaie les requêtes non gérées localement vers `storeapi.kobo.com` pour conserver la boutique Kobo tout en fusionnant la bibliothèque CWA.
  - **[Amélioration CWA]** **Mode 100% hors-ligne / sans compte Kobo** : émulation locale complète de `POST /v1/auth/device`, `POST /v1/auth/refresh`, `POST /v1/auth/add-device` (fix v4.0.8 pour liseuses neuves/réinitialisées), découverte OIDC `/.well-known/openid-configuration`, endpoints Kobo Plus `/v1/products/featuredforkoboplus/` et `/v1/categories/<category>/products`.
  - **Conversion KEPUB à la volée** : convertit automatiquement les EPUB via `kepubify` lors du téléchargement Kobo si aucun `.kepub` n'existe déjà, avec détection `EPUB3FL` (*Fixed-Layout* via `rendition:layout`).
  - **Cache-busting des couvertures** (`cps/kobo_cover_cache.py`) **[Ajout CWA]** : suffixe l'ID d'image par le `mtime` de `cover.jpg` (`<uuid>-<mtime>`) afin que les Kobo rechargent les couvertures modifiées.
  - **Synchronisation sélective & Suppression bidirectionnelle** **[Ajout CWA]** :
    - Mode `kobo_only_shelves_sync` : ne synchronise que les livres appartenant aux étagères marquées `kobo_sync=1` **et aux Magic Shelves marquées `kobo_sync=1`** (si `config_kobo_sync_magic_shelves=1`).
    - **Two-Way Shelf Deletion** : lorsqu'un livre est retiré de toutes les étagères/Magic Shelves synchronisées (ou archivé), CWA émet automatiquement un `ChangedEntitlement` avec `IsRemoved: True` pour le supprimer de la liseuse.
  - **Collections / Tags Kobo** : création, renommage, ajout/retrait d'items et suppression bidirectionnels (`NewTag`/`ChangedTag`/`DeletedTag` ↔ `Shelf` / `MagicShelf`).
  - **ReadingState** : synchronisation bidirectionnelle de la progression (`GET`/`PUT /v1/library/<uuid>/state`), emplacement, temps passé/restant, statut `ReadBook`, et push vers **Hardcover**.
  - **Force Full Kobo Sync** : bouton dans le profil utilisateur effaçant `KoboSyncedBooks` pour forcer une resynchronisation complète.
- **Synchronisation des Annotations & Surlignages Kobo → Hardcover** (`cps/readingservices.py`) — **[Ajout CWA]** :
  - Intercepte `PATCH /api/v3/content/<entitlement_id>/annotations` envoyé par les firmwares Kobo récents (avec option de proxy vers `readingservices.kobo.com`).
  - **`EpubProgressCalculator`** : ouvre le fichier EPUB/KEPUB local, parse le spine OPF et calcule le pourcentage de lecture exact pondéré par le nombre de caractères réels jusqu'au `StartContainerPath` / `ContentId` de l'annotation.
  - Crée, met à jour ou supprime les entrées correspondantes dans le *Reading Journal* de **Hardcover.app** (avec échappement Markdown/HTML anti-injection et suivi de correspondance dans `kobo_annotation_sync`), en respectant la blacklist par livre (`HardcoverBookBlacklist`).

### 13.2 KOReader Sync (KOSync) & Plugin Officiel — **[Ajout CWA]**
Implémenté dans `cps/progress_syncing/` + plugin Lua embarqué `koreader/plugins/cwasync.koplugin/` (v1.0.2) :
- **Page d'installation intégrée** : `GET /kosync` permet de télécharger l'archive du plugin `cwasync.koplugin` et guide la configuration.
- **Protocole KOSync adapté** (`cps/progress_syncing/protocols/kosync.py`) :
  - Endpoints : `GET /kosync/users/auth`, `GET /kosync/syncs/progress/<document>`, `PUT /kosync/syncs/progress`.
  - **Authentification** : HTTP Basic Auth (RFC 7617) compatible avec les mots de passe salés Werkzeug, LDAP (avec fallback local) et Reverse Proxy Header Auth — évitant la faiblesse MD5 du serveur KOSync standard.
- **Identification résiliente par Checksum Partiel MD5** (`cps/progress_syncing/checksums/koreader.py`, `manager.py`) :
  - Implémente à l'identique l'algorithme `partialMD5()` de KOReader (reproduisant le masquage 5 bits / débordement 32 bits de LuaJIT `bit.lshift(1024, 2*i)` sur 12 échantillons de 1024 octets de `0` à `1 Gio`).
  - **Historique complet** dans `book_format_checksums` (calculé à l'import, enforcement, EPUB fixer, conversion, téléchargement OPDS avec métadonnées embarquées, et backfill au démarrage) : une ancienne copie d'un livre déjà sur la liseuse reste reconnue même après modification du fichier côté serveur.
  - Dès qu'un document est apparié à un `book_id`, la progression est consolidée sous `book_id` (partagée entre formats).
- **Pont inter-écosystèmes** : une mise à jour KOReader met automatiquement à jour `ReadBook`, `KoboReadingState`/`KoboBookmark` (visibilité web & Kobo), le lecteur web EPUB (`kosyncPercent`), **et pousse la progression vers Hardcover.app**.
- **Plugin Lua `cwasync.koplugin`** : supporte auto-sync configurable par nombre de pages tournées, stratégies `Prompt` / `Auto (Silent)` / `Disable` séparées pour avance (*sync_forward*) et recul (*sync_backward*), debounce 25s, requêtes HTTP asynchrones (Turbo/Spore).

### 13.3 OPDS (Open Publication Distribution System) — **[Socle CW + Extensions CWA]**
Implémenté dans `cps/opds.py` (814 lignes) :
- Flux Atom XML (`/opds`) avec pagination (`config_books_per_page`), recherche OpenSearch (`/opds/osd`, `/opds/search`, `/opds/search/<query>`), téléchargement direct (`/opds/download/<id>/<format>`) avec embedding de métadonnées optionnel + calcul checksum KOReader, et couvertures/miniatures (`/opds/cover/<id>`, `/opds/thumb/<id>`).
- **Authentification OPDS** : HTTP Basic Auth (local + LDAP + **[Ajout CWA]** auto-création LDAP/Reverse Proxy), rate-limit 3/min sur les échecs, respect strict des droits de téléchargement et des restrictions tags/colonnes de l'utilisateur.
- **Flux disponibles** : `new`, `hot`, `rated`, `discover`, `readbooks`, `unreadbooks`, `books` (index alphabétique par lettre), `author` (index alphabétique), `category` (index alphabétique), `series` (index alphabétique), `publisher`, `ratings`, `formats`, `language`, `shelfindex` / `shelf/<id>`, **`magicshelfindex` / `magicshelf/<id>` [Ajout CWA]**.
- **[Ajouts CWA OPDS]** :
  - **Exposition granulaire des étagères** (`opds_only_shelves_sync`, `OPDSShelfExposure`, `OPDSMagicShelfExposure`).
  - **Personnalisation du menu racine OPDS par utilisateur** (`view_settings['opds']` : masquage et réordonnancement des entrées du catalogue).
  - Endpoint JSON `/opds/stats` (compteurs catalogue).
- **Calibre Companion** : endpoint `/ajax/book/<uuid>` (`cps/opds.py`) exposant les métadonnées JSON par UUID.

### 13.4 Send-to-Kindle / Send-to-eReader (Email) — **[Socle CW + Refonte CWA]**
Implémenté dans `cps/tasks/mail.py`, `cps/services/gmail.py`, `cps/helper.py`, `cps/tasks/auto_send.py`, `cps/templates/detail.html` (`cwa-wiki/Auto-Send-System.md`) :
- **Transports** : SMTP standard (clair / STARTTLS / SSL, avec option `SMTP_ALLOW_UNVERIFIED_SSL=true`, mot de passe chiffré Fernet, suivi de progression par chunks 8 Ko) **ou Gmail API via OAuth 2.0** (`cps/services/gmail.py`, `credentials.json`).
- **Auto-conversion préalable** : si le livre n'existe pas dans un format compatible e-reader (priorité EPUB/MOBI/PDF...), enchaîne `TaskConvert` → `TaskEmail`, et embarque optionnellement les métadonnées à jour via `calibredb export`.
- **[Ajouts CWA Send-to-eReader]** :
  - **Modale multi-destinataires & ad-hoc** : cases à cocher pour choisir parmi plusieurs adresses e-reader configurées dans le profil, champ d'adresses supplémentaires ponctuelles (si `allow_additional_ereader_emails=1`), envoi à d'autres utilisateurs de l'instance, choix manuel du format.
  - **Objet d'email personnalisable par utilisateur** (`kindle_mail_subject`, ex. `"convert"`).
  - **Auto-Send à l'ingest** : envoi automatique différé (1-60 min, persistant dans `cwa_scheduled_jobs`) pour laisser le temps à l'EPUB Fixer et à l'Auto-Metadata Fetch de s'exécuter, avec routage par sous-dossier `/cwa-book-ingest/<username>/`.

### 13.5 Autres Intégrations Externes
- **Hardcover.app** — **[Ajout CWA]** : GraphQL metadata provider + éditions, Auto-Fetch IDs planifié + file de révision, synchro progression (depuis Kobo & KOReader), synchro annotations/surlignages Kobo → Journal Hardcover, blacklist par livre, token global (`HARDCOVER_TOKEN`) ou individuel par utilisateur.
- **Goodreads** (`cps/services/goodreads_support.py`) — **[Socle CW]** : affichage de la biographie d'auteur et de la liste de ses autres ouvrages sur la page auteur (`author.html`) si clé API Goodreads configurée.
- **Google Drive** (`cps/gdrive.py`, `cps/gdriveutils.py`) — **[Socle CW]** : stockage cloud de la bibliothèque Calibre.
- **Calibre-Web Companion** (`README.md`) — **[Écosystème affilié]** : application mobile Flutter Material You tierce (`doen1el/calibre-web-companion`) compatible CWA.

---

## 14. Utilisateurs, Authentification, Permissions & Sécurité

### 14.1 Méthodes d'Authentification (`cps/web.py`, `cps/usermanagement.py`, `cps/oauth_bb.py`, `cps/remotelogin.py`, `cps/services/simpleldap.py`)
1. **Authentification locale** — **[Socle CW]** :
   - Hash Werkzeug (`werkzeug.security`), politique de complexité configurable (`config_password_policy` : longueur min 1-40, chiffre, minuscule, majuscule, caractère, caractère spécial).
   - Auto-inscription publique optionnelle (`config_public_reg`) avec envoi de mot de passe par email et filtrage de domaines email autorisés/interdits (`Registration`).
   - Réinitialisation de mot de passe par email et script/procédure admin (`cwa-wiki/Resetting-Passwords-(admin-&-user).md`).
   - **[Ajout CWA]** Bouton *Show Password* sur l'écran de connexion et option **`config_disable_standard_login`** pour forcer exclusivement OAuth/SSO.
2. **Guest / Utilisateur anonyme** — **[Socle CW]** : accès lecture seule optionnel (`config_anonbrowse`) avec permissions et visibilité sidebar dédiées sur le compte `Guest`.
3. **Magic Link & QR Code (Connexion distante liseuse)** (`cps/remotelogin.py`, `/remote/login`) — **[Socle CW]** :
   - Permet de se connecter sur une liseuse (clavier pénible) en affichant un code court + QR Code à valider depuis un téléphone déjà connecté (`/remote/verify/<token>`, validité 10 minutes, `RemoteAuthToken.token_type=0`).
4. **LDAP / Active Directory / OpenLDAP / FreeIPA** (`cps/services/simpleldap.py`, `cps/admin.py`, `cwa-wiki/LDAP-Authentication.md`) — **[Socle CW + Ajout CWA]** :
   - Modes bind : anonyme, non authentifié, simple bind (mot de passe chiffré Fernet).
   - TLS / SSL avec certificats CA / client personnalisés, filtrage par groupe LDAP, import massif des membres d'un groupe (`/import_ldap_users`), fallback vers le mot de passe local si le serveur LDAP est injoignable.
   - **[Ajout CWA]** **`config_ldap_auto_create_users`** : provisionnement automatique des utilisateurs LDAP dès leur première connexion web ou OPDS.
5. **OAuth 2.0 & Generic OIDC (Refonte complète)** (`cps/oauth_bb.py` 1098 lignes, `cwa-wiki/OAuth-Configuration.md`) — **[Socle CW → Refonte majeure CWA v4]** :
   - Fournisseurs : **GitHub**, **Google**, et **Generic OIDC** (Authentik, Authelia, Keycloak, PocketID, Azure AD, Okta, etc.).
   - `GenericOIDCSession` : auto-découverte via `metadata_url` ou `/.well-known/openid-configuration`, surcharge manuelle des endpoints (`authorize`, `token`, `userinfo`), normalisation des scopes, contrôle SSL (`OAUTH_SSL_STRICT`), mapping personnalisé des claims JWT/UserInfo (`username_mapper`, `email_mapper`), texte du bouton personnalisable (`login_button`), hôte de redirection configurable (`config_oauth_redirect_host`).
   - Gestion automatique des droits admin par groupe OIDC (`oauth_admin_group`), protégée par un interrupteur explicite (`config_enable_oauth_group_admin_management`) et une **protection anti-lockout** empêchant la révocation du dernier administrateur.
   - Stockage atomique des jetons OAuth en base (`OAuth`) évitant le dépassement des cookies 4 Ko et les boucles de redirection.
   - Endpoints de diagnostic intégrés dans l'admin : `/admin/test_oidc` et `/admin/test_metadata`.
6. **Reverse Proxy Header Auth** (`cps/usermanagement.py`, `cwa-wiki/Reverse-Proxy-Authentication.md`) — **[Socle CW + Ajout CWA]** :
   - Lecture d'un en-tête HTTP configurable (`config_reverse_proxy_login_header_name`, ex. `Remote-User` pour Authelia, Authentik, Traefik ForwardAuth).
   - **[Ajout CWA]** **`config_reverse_proxy_auto_create_users`** : crée automatiquement les nouveaux comptes à la volée en lisant aussi `Remote-Email` / `X-Remote-Email`.

### 14.2 Permissions, Rôles & Visibilité (`cps/constants.py`, `cps/ub.py`)
- **Bitmask de 9 rôles (`User.role`)** — **[Socle CW]** :
  1. `ROLE_ADMIN (1)` — Administration complète
  2. `ROLE_DOWNLOAD (2)` — Téléchargement & Send-to-eReader
  3. `ROLE_UPLOAD (4)` — Upload de livres/formats
  4. `ROLE_EDIT (8)` — Édition des métadonnées & accès Duplicates
  5. `ROLE_PASSWD (16)` — Changement de son propre mot de passe
  6. `ROLE_ANONYMOUS (32)` — Compte invité
  7. `ROLE_EDIT_SHELFS (64)` — Création/édition d'étagères publiques
  8. `ROLE_DELETE_BOOKS (128)` — Suppression de livres/formats
  9. `ROLE_VIEWER (256)` — Lecteur web intégré (EPUB/PDF/Comics/Audio)
- **Bitmask de visibilité de la barre latérale (`User.sidebar_view`, 19 drapeaux)** — **[Socle CW + Ajout CWA]** :
  - `DETAIL_RANDOM`, `SIDEBAR_LANGUAGE`, `SIDEBAR_SERIES`, `SIDEBAR_CATEGORY`, `SIDEBAR_HOT`, `SIDEBAR_RANDOM`, `SIDEBAR_AUTHOR`, `SIDEBAR_BEST_RATED`, `SIDEBAR_READ_AND_UNREAD`, `SIDEBAR_RECENT`, `SIDEBAR_SORTED`, `SIDEBAR_PUBLISHER`, `SIDEBAR_RATING`, `SIDEBAR_FORMAT`, `SIDEBAR_ARCHIVED`, `SIDEBAR_DOWNLOAD`, `SIDEBAR_LIST`, `SIDEBAR_RECENT_BOOKS`, et **[Ajout CWA]** **`SIDEBAR_DUPLICATES`**.
- **Restrictions de contenu fines** (`cps/ub.py`, `cps/admin.py`) — **[Socle CW]** :
  - Tags autorisés / interdits (`allowed_tags`, `denied_tags`) et valeurs de colonne personnalisée autorisées / interdites (`allowed_column_value`, `denied_column_value`), définissables globalement par défaut ou par utilisateur.
  - Filtrage par langue par défaut (`default_language`).

### 14.3 Sécurité & Durcissement (`cps/__init__.py`, `cps/internal_api.py`, `scripts/cwa_internal_auth.py`)
- **Protection CSRF** : Flask-WTF `CSRFProtect` couvrant tous les formulaires et requêtes AJAX (exemptions strictes sur APIs stateless Kobo, KOSync, OPDS, webhook GDrive).
- **En-têtes de sécurité HTTP** (`cps/__init__.py`) : `Content-Security-Policy` (mode strict ou relâché pour lecteurs), `X-Content-Type-Options: nosniff`, `X-Frame-Options: SAMEORIGIN`, `X-XSS-Protection`, HSTS en HTTPS, `SESSION_COOKIE_SECURE` et `COOKIE_PREFIX` configurables.
- **Rate Limiting** : Flask-Limiter (`config_ratelimiter`, stockage mémoire ou backend externe URI ex. Redis via `config_limiter_uri` + options `config_limiter_options`) appliqué sur login, OPDS et Kobo Auth (3/min).
- **Authentification des API internes CWA (`@internal_only`)** — **[Ajout CWA]** (`cps/internal_api.py`, `scripts/cwa_internal_auth.py`) :
  - Les endpoints internes appelés par les scripts s6 (`/cwa-internal/reconnect-db`, `/cwa-internal/schedule-autosend`, etc.) exigent **à la fois** une connexion socket loopback réelle (vérifiant `werkzeug.proxy_fix.orig['REMOTE_ADDR']` non spoofable par `X-Forwarded-For`) **et** un jeton secret aléatoire 256 bits échangé via fichier `0600` (`/tmp/cwa_internal_token`) dans l'en-tête `X-CWA-Internal-Token` comparé en temps constant (`hmac.compare_digest`).
- **Protection SSRF** : `cps/cw_advocate/` bloque les adresses locales/privées lors du téléchargement de couvertures par URL (`--allow-localhost` requis pour débrayer).
- **Audit & Fail2ban** : journalisation dédiée des accès (`config_access_log`, `config_access_logfile`) et enregistrement des échecs de connexion (`LOGIN_FAILED` + IP) visibles dans le dashboard Stats CWA (`cwa-wiki/Authentication-Security-Guide.md`).

---

## 15. Notifications, Tâches de Fond & Automatisation Système

### 15.1 Architecture des Tâches de Fond
Double architecture complémentaire :
1. **File interne Flask (`WorkerThread` + `APScheduler`)** (`cps/services/worker.py`, `cps/services/background_scheduler.py`, `cps/schedule.py`) — **[Socle CW + Extensions CWA]** :
   - **Tâches stock Calibre-Web (`cps/tasks/`)** :
     - `TaskConvert` (conversion ebook/kepubify + enchaînement mail)
     - `TaskEmail` (envoi SMTP/Gmail)
     - `TaskUpload` (journalisation upload)
     - `TaskBackupMetadata` (écriture `metadata.opf` des livres `metadata_dirtied`)
     - `TaskGenerateCoverThumbnails`, `TaskGenerateSeriesThumbnails`, `TaskClearCoverThumbnailCache`
     - `TaskReconnectDatabase` (reconnexion DB asynchrone dans le worker pour éviter les races #1355)
     - `TaskClean` (nettoyage sessions expirées / tokens)
   - **Tâches ajoutées par CWA (`cps/tasks/`)** :
     - `TaskAutoSend` : envoi différé automatique vers liseuse.
     - `TaskDuplicateScan` : scan complet ou incrémental de l'index doublons + auto-résolution optionnelle.
     - `TaskAutoHardcoverID` : récupération planifiée par lots des identifiants Hardcover.
     - `TaskConvertLibraryRun` & `TaskEpubFixerRun` (`cps/tasks/ops.py`) : wrappers permettant de suivre en direct (parsing heuristique `n/total` dans les logs) et d'annuler depuis l'UI Tasks les scripts CLI `convert_library.py` et `kindle_epub_fixer.py`.
     - `TaskCleanArchivedBooks` : nettoyage périodique des références `archived_book` obsolètes.
   - **Persistance & Réhydratation** **[Ajout CWA]** : les jobs différés (`auto_send`, `convert_library`, `epub_fixer`) stockés dans `cwa_scheduled_jobs` sont automatiquement replanifiés au démarrage de Flask (`register_startup_tasks()`).
   - **Annulation intelligente** **[Ajout CWA]** : `WorkerThread.cancel_tasks_for_book(book_id)` annule les tâches en attente si un livre est supprimé ou fusionné.
   - **Planification configurable** : heure de début et durée max des tâches quotidiennes Calibre-Web (`schedule_edit.html`), cron dédié aux doublons (`duplicate_scan_cron` / horaire), planification flexible Hardcover (toutes les 1h-12h / quotidien / hebdo / mensuel), nettoyage archives (`archived_cleanup_schedule`).
2. **Daemons système s6-overlay** — **[Ajout CWA]** : `cwa-ingest-service`, `metadata-change-detector`, `cwa-auto-zipper`, `cwa-web-watchdog` (détaillés en §1.5 et §4).

### 15.2 Suivi UI & Système de Notifications
- **Panneau Tasks** (`/tasks`, `cps/tasks_status.py`, `cps/templates/tasks.html`) — **[Socle CW + Amélioration CWA]** : affiche en temps réel les tâches en attente, en cours (barre de progression), terminées, échouées ou annulées, avec bouton d'annulation pour les tâches `is_cancellable`, et conserve les 20 dernières tâches terminées (`TASK_CLEANUP_TRIGGER`).
- **Notifications UI** (`cps/render_template.py`, `cps/templates/layout.html`) :
  - **Pas de canaux externes** (aucune intégration Discord, Telegram, Gotify, Apprise, Pushover ou webhooks génériques).
  - **Bannières & badges in-app [Ajouts CWA]** :
    - Notification quotidienne de **mise à jour CWA disponible** pour les admins (`cwa_update_notifications`, lien vers GitHub Releases).
    - Badge/popover de **doublons détectés** dans la barre latérale (aperçu des 3 premiers groupes + indicateur de cache obsolète + bannière d'initialisation unique de l'index).
    - Bannière d'appel à **contribution aux traductions** comptant en direct via `polib` les chaînes manquantes de la locale courante (`contribute_translations_notifications`).
    - Bannière de retour temps réel du bouton **Refresh Library** (polling `/cwa-library-refresh/messages`).
    - Toasts flottants d'action sur la fiche livre (`#action-toast`).
    - Avertissement d'architecture CPU non supportée (`cwa_arch_warning`) et notice de migration thème (`theme_migration`).

---

## 16. Administration, Configuration, Sauvegardes & Observabilité

### 16.1 Panneaux d'Administration
- **Panneau Admin Calibre-Web** (`/admin`, `cps/admin.py`, `cps/templates/admin.html`) — **[Socle CW + Ajouts CWA]** :
  - Gestion des utilisateurs (création, édition, suppression, bulk edit dans `user_table.html`, réinitialisation mot de passe, import LDAP).
  - Configuration base de données (`config_db.html` : chemin bibliothèque, mode Split Library, Google Drive), Configuration serveur/sécurité/LDAP/OAuth/Kobo/Hardcover/OPDS (`config_edit.html`), Configuration UI/visibilité/colonnes (`config_view_edit.html`), Configuration email SMTP/Gmail (`email_edit.html`), Planification (`schedule_edit.html`).
  - Actions maintenance : Reconnect Calibre DB, Update Thumbnail Cache, Queue Metadata Backup, Restart / Shutdown serveur, **[Ajouts CWA]** raccourcis directs vers **CWA Settings**, **CWA Library Conversion Service**, **Run Hardcover Auto-Fetch**, **Review Hardcover Matches**, et **Restore Calibre DB (Last Resort)**.
- **Panneau CWA Settings** (`/cwa-settings`, `cps/cwa_functions.py`, `cps/templates/cwa_settings.html`) — **[Ajout CWA]** :
  - Interface dédiée organisée par cartes regroupant les 60+ paramètres `cwa_settings` : Auto-Convert (activation, format cible, formats ignorés/conservés), Auto-Ingest (formats ignorés, automerge, timeouts, nettoyage temps), Auto-Backup (imports, conversions, EPUB fixes, auto-zip), EPUB Fixer (normal/agressif), Cover/Metadata Enforcement, Auto-Metadata Fetch (hiérarchie glisser/ordonner, activation par provider, sélection par champ, Smart Mode), Auto-Send (délai), Hardcover Auto-Fetch (planning, confiance min, batch, rate limit), Duplicate Detection & Auto-Resolution (critères, méthode, cron, debounce, stratégie, pondération JSON des formats, cooldown), KOReader Sync (activation), Archived Cleanup, Notifications, Mobile Blur, Cover Download Max MB.
  - Bouton de réinitialisation aux valeurs par défaut (`/cwa-settings` reset).

### 16.2 Sauvegardes & Restauration d'Urgence
- **Sauvegardes automatiques des fichiers traités** — **[Ajout CWA]** :
  - Répertoires `/config/processed_books/{imported,converted,failed,fixed_originals,duplicate_resolutions}`, archivés automatiquement chaque soir en `.zip` par `cwa-auto-zipper` (`scripts/auto_zip.py`).
- **Sauvegarde des métadonnées OPF** (`TaskBackupMetadata`, `cps/tasks/metadata_backup.py`) — **[Socle CW]** : régénère les fichiers `metadata.opf` dans chaque répertoire de livre (local ou Google Drive).
- **Outil de Restauration Calibre DB « Last Resort »** (`/admin/restore_calibre_db`, `cps/admin.py`) — **[Ajout CWA]** :
  - Séquence atomique sécurisée en cas de corruption grave de `metadata.db` : crée des sauvegardes horodatées de `metadata.db` et `app.db`, acquiert les verrous `ingest_processor.lock` et `cover_enforcer.lock`, ferme toutes les sessions SQLAlchemy, exécute `calibredb check_library` (pré-check), lance `calibredb restore_database --really-do-it`, purge proprement les 13 tables liées aux livres dans `app.db` (`book_read_link`, `book_shelf_link`, `bookmark`, `archived_book`, `kobo_synced_books`, `kobo_reading_state`, `kobo_annotation_sync`, `hardcover_book_blacklist`, `hardcover_match_queue`, `downloads`, `magic_shelf_cache`, etc.), ré-exécute `calibredb check_library` (post-check), puis reconnecte la base.
- *(Note : pas d'outil intégré de backup planifié vers S3/Restic/distant des bases `app.db`/`cwa.db` ; ceux-ci reposent sur le montage `/config`.)*

### 16.3 Observabilité, Monitoring & Journaux
- **CWA Check Monitoring Services** (`/cwa-check-monitoring`, `scripts/check-cwa-services.sh`, `cps/cwa_functions.py`) — **[Ajout CWA]** : vérifie l'état `s6-rc` en direct des daemons `cwa-ingest-service` et `metadata-change-detector` (avec codes de retour distincts 0/1/2/3).
- **Visualiseur de logs intégré** :
  - **[Socle CW]** `/admin/logfile` (`logviewer.html`) : consultation dans le navigateur du log applicatif `calibre-web.log` et du log d'accès `access.log`, avec changement dynamique du niveau de log (`DEBUG`, `INFO`, `WARNING`, `ERROR`).
  - **[Ajout CWA]** `/cwa-logs` (`cwa_list_logs.html`, `cwa_read_log.html`) : consultation et téléchargement des journaux archivés `/config/log_archive` (conversions, EPUB fixer) + streaming live `/convert-library-status` et `/cwa-epub-fixer-status`.
- **Healthchecks & Page About** :
  - **[Ajout CWA]** `GET /health/live` (liveness ultra-légère sans DB pour `cwa-web-watchdog`) et `GET /health` (readiness vérifiant `SELECT 1` sur `metadata.db`, retournant JSON statut/uptime/version), plus `HEALTHCHECK` Docker avec timeout et fallback HTTPS.
  - **[Socle CW + Ajout CWA]** `/admin/about` (`cps/about.py`) : inventaire complet des versions installées (CWA, Python, Flask, SQLAlchemy, Calibre, Kepubify, ImageMagick, UnRAR, bibliothèques Python).

---

## 17. Expérience Utilisateur, UI/UX, Internationalisation & Accessibilité

### 17.1 Interface, Thèmes & Responsive
- **Socle Frontend** : **[Socle CW + Modernisation CWA]** Templates Jinja2 serveur, Bootstrap 3, jQuery, Bootstrap-Table, TinyMCE, jQuery QueryBuilder, Chart.js (pour les graphiques Stats CWA).
- **Thèmes (`g.current_theme`)** :
  - **[Socle CW]** Deux thèmes historiques : `0` (Standard clair) et `1` (**caliBlur**, thème sombre inspiré de Plex avec arrière-plan flouté dynamiquement depuis la couverture du livre, `caliBlur.css`, `caliBlur.js`).
  - **[Décision CWA v4]** Le thème clair (`0`) est **temporairement désactivé et forcé vers `caliBlur` sombre (`1`)** par `cwa-init/run` et `cps/ub.py` en attendant le futur frontend Svelte (v5.0.0). Le bouton *Switch Theme* dans la navbar est grisé (`disabled`) et `/cwa-switch-theme` affiche un avertissement.
  - **[Ajouts CWA CSS/UX]** `cwa.css`, `caliBlur_override.css`, `layout-refresh.css`, `duplicates-notifications.css` :
    - Fiche livre modernisée en carte glassmorphique (`detail.html`) avec édition inline (note, tags, étagères, copie UUID), actions rapides au survol des couvertures (*Mark as Read*, *Send to eReader*, *Edit*).
    - Option **`enable_mobile_blur`** permettant d'activer/désactiver le flou d'arrière-plan sur mobile (désactivé par défaut pour la performance).
    - Photos de profil utilisateur (`profile_pictures.html`, `/me/profile-picture`) avec prévisualisation et redimensionnement côté client, stockées en base64 (<= 500 Ko) dans `/config/user_profiles.json`.
    - Bouton **Refresh Library** directement dans la barre supérieure pour forcer une reconnexion/actualisation immédiate.
    - Optimisations mobile (tableaux responsives, zones tactiles élargies, mise en page mobile dédiée) et **mode léger automatique (`simple`)** pour navigateurs e-ink (Kindle, Kobo, Tolino, Bookeen).
    - **WebP + Lazy Loading** : conversion des arrière-plans et miniatures en WebP (gain annoncé de 97% de poids de page) et attribut `loading="lazy"`.
    - Métadonnées OpenGraph (`og:type="book"`, `og:title`, `og:description`, `og:image`) sur la fiche livre pour des partages enrichis.
    - Support *Add to Home Screen* (`mobile-web-app-capable`), sans Service Worker PWA complet ni mode hors-ligne web.

### 17.2 Internationalisation (i18n) & Accessibilité
- **Internationalisation** (`cps/translations/`, `babel.cfg`, `messages.pot`) — **[Socle CW + Contributions CWA]** :
  - **28 langues compilées** en plus de l'anglais par défaut : `ar`, `cs`, `de`, `el`, `es`, `fi`, `fr`, `gl`, `hu`, `id`, `it`, `ja`, `km`, `ko`, `nl`, `no`, `pl`, `pt`, `pt_BR`, `ru`, `sk`, `sl`, `sv`, `tr`, `uk`, `vi`, `zh_Hans_CN`, `zh_Hant_TW`.
  - Sélection par utilisateur (`user.locale`) ou détection `Accept-Language` (gestion robuste des en-têtes wildcard `*`).
  - **[Ajout CWA]** Détection dynamique des chaînes non traduites dans `messages.po` via `polib` pour inviter les utilisateurs à contribuer (`cwa-wiki/Contributing-Translations.md`).
- **Accessibilité** :
  - Attributs ARIA présents sur les boutons d'action, barres d'outils, modales, lecteur PDF.js, toasts (`role="status"`, `aria-live="polite"`), classes `sr-only` pour lecteurs d'écran, navigation clavier complète dans les lecteurs EPUB/PDF/Comics/TXT.
  - Pas d'audit WCAG formel ni de mode haut contraste / police OpenDyslexic dédiés (hors choix de polices limité dans le lecteur EPUB).

---

## 18. Particularités Uniques & Fonctionnalités « Pépites » / Cachées dans le Code

Voici les mécanismes originaux, subtils ou peu documentés découverts directement dans le code source de CWA — particulièrement inspirants (ou instructifs comme pièges à éviter) pour concevoir **Yolk** :

1. **Architecture « Zero-Desktop Calibre » pilotée par s6-overlay + hooks fichiers** (`scripts/ingest_processor.py`, `scripts/cover_enforcer.py`, `root/etc/s6-overlay/`) :
   - Au lieu de réimplémenter le format EPUB/AZW3 ou les conversions en Python pur, CWA délègue le travail lourd aux binaires officiels Calibre (`calibredb`, `ebook-convert`, `ebook-polish`) et `kepubify` via des daemons s6 isolés, en passant **même les uploads web** par le dossier surveillé `/cwa-book-ingest` avec des manifestes sidecar `.cwa.json` pour les ajouts de formats.
2. **Cover & Metadata Enforcer avec mise à niveau EPUB2 → EPUB3 automatique** (`scripts/cover_enforcer.py`) :
   - L'invocation `ebook-polish -c cover.jpg -o metadata.opf -U` ne se contente pas d'injecter la couverture et le `metadata.opf` dans les EPUB/AZW3 après chaque édition UI : le drapeau `-U` met silencieusement à jour les EPUB 2 vers EPUB 3, avec regroupement (*coalescing*) des logs multiples par `book_id`.
3. **Historique immuable de Checksums Partiels MD5 KOReader reproduisant un bug/quirk LuaJIT** (`cps/progress_syncing/checksums/koreader.py`, `manager.py`) :
   - Le code reproduit délibérément le débordement 32 bits et le masque 5 bits de `bit.lshift(1024, 2*i)` de LuaJIT pour correspondre exactement aux hashs de KOReader, et **conserve indéfiniment chaque version historique du hash** dans `book_format_checksums` (après ingest, enforcement, EPUB fixer, conversion, export OPDS). Ainsi, une liseuse contenant une vieille copie d'un livre continue de synchroniser sa progression !
4. **Pont Triple de Progression & Annotations (Kobo ↔ KOReader ↔ Web Reader ↔ Hardcover)** (`cps/readingservices.py`, `cps/progress_syncing/protocols/kosync.py`, `cps/templates/read.html`) :
   - `EpubProgressCalculator` dans `cps/readingservices.py` parse réellement le spine XML de l'EPUB/KEPUB local pour traduire un sélecteur Kobo en pourcentage exact pondéré en caractères, converti ensuite en numéro de page d'édition Hardcover pour poster des citations/notes formatées en Markdown échappé dans le *Reading Journal* Hardcover !
   - De son côté, une sync KOReader met à jour `ReadBook`, `KoboReadingState`, la position de départ du lecteur web (`kosyncPercent`) et Hardcover.
5. **Routage Auto-Send par sous-dossier utilisateur dans l'ingest** (`scripts/ingest_processor.py`) :
   - Déposer un livre dans `/cwa-book-ingest/<username>/livre.epub` cible automatiquement l'auto-send vers les liseuses de cet utilisateur précis, avec persistance SQLite des tâches différées (`cwa_scheduled_jobs`) survivant aux redémarrages du conteneur.
6. **Watchdog Anti-Deadlock avec dump de piles Python `SIGUSR1`** (`root/etc/s6-overlay/s6-rc.d/cwa-web-watchdog/run`, `cps/main.py`) :
   - Pour contrer les deadlocks historiques GIL/SQLite UDF de Flask+Calibre, un daemon dédié surveille `/health/live` (sans DB) et, avant de tuer `cps.py` par `SIGKILL`, envoie `SIGUSR1` pour imprimer dans les logs la pile exacte de chaque thread via `faulthandler`.
7. **Patch ELF Qt6 automatique au boot selon la version du noyau hôte** (`root/etc/s6-overlay/s6-rc.d/cwa-init/run`) :
   - Si le noyau Linux de l'hôte (ex. vieux NAS Synology) est `< 6.0`, `cwa-init` exécute `strip --remove-section=.note.ABI-tag` sur tous les `/app/calibre/lib/libQt6*.so*` pour permettre à Calibre 9 de démarrer malgré une glibc/Qt6 exigeant un noyau récent.
8. **Outil « Last Resort » de reconstruction de `metadata.db` depuis le système de fichiers** (`cps/admin.py` `/admin/restore_calibre_db`) :
   - Orchestre sauvegarde, verrouillage inter-services, `calibredb check_library`, `calibredb restore_database --really-do-it`, et purge coordonnée des 13 tables référençant les `book_id` dans `app.db`.
9. **Auth inter-processus loopback + secret `0600` résistant au spoofing `X-Forwarded-For`** (`cps/internal_api.py`, `scripts/cwa_internal_auth.py`) :
   - Vérifie le socket pair d'origine avant `ProxyFix` (`werkzeug.proxy_fix.orig['REMOTE_ADDR']`) combiné à un jeton partagé 256 bits (`X-CWA-Internal-Token`).
10. **Index incrémental de doublons + Cache-busting Kobo + Réparation EPUB `container.xml` à la volée** (`cps/duplicate_index.py`, `cps/kobo_cover_cache.py`, `cps/web.py`) :
    - L'index de doublons empreinte les critères actifs (`criteria_fingerprint`), le cache-busting Kobo injecte le `mtime` dans l'UUID image sans casser les anciens clients, et le serveur web répare à la volée les `container.xml` à double déclaration XML dans `/config/epub_fixes/`.
11. **Bibliothèque NLP `compromise.min.js` chargée mais orpheline & méthodes EPUB Fixer dormantes** :
    - `cps/templates/layout.html` charge toujours `compromise.min.js` (héritage Calibre-Web/caliBlur) sans aucun appel actif dans les scripts JS.
    - Dans `scripts/kindle_epub_fixer.py`, 5 méthodes avancées (`strip_embedded_fonts`, `remove_javascript`, `validate_images`, `validate_css`, `strip_amazon_identifiers`) sont codées dans la classe `EPUBFixer` mais ne sont actuellement pas invoquées par `process()`.
    - Dans `cps/metadata_helper.py`, la branche d'application de couverture lors de l'Auto-Metadata Fetch contient encore un `pass` (`TODO`), ce qui est un bon exemple de différence entre documentation marketing et vérité du code source.
12. **CLI intégrés & outils développeurs** (`scripts/setup-cwa.sh`, `cps/cwa_functions.py`) :
    - Commandes shell directes dans le conteneur (`cover-enforcer`, `convert-library`, `kindle-epub-fixer`, `check-cwa-services`), et système WIP d'avatars base64 (`/me/profile-picture` → `/config/user_profiles.json`).
