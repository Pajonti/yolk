# Analyse Fonctionnelle & Architecturale Exhaustive — Bindery (`vavallee/bindery`)

> **Méthodologie** : Inventaire réalisé exclusivement à partir du code source réel et de la documentation officielle présents dans le dépôt (`cmd/`, `internal/`, `web/`, `docs/`, `charts/`, `tools/`, `Dockerfile`, `Makefile`, `go.mod`, `README.md`, `PRIVACY.md`). Chaque capacité, limite, constante et comportement est sourcé par ses chemins de fichiers relatifs au dépôt.

---

## 1. Identité, Stack Technique & Architecture Runtime

### 1.1 Identité & Positionnement Produit
- **Nom** : **Bindery** (`github.com/vavallee/bindery`, `README.md`, `go.mod`).
- **Mission** : Gestionnaire automatisé d'acquisition et d'organisation d'**ebooks et de livres audio (audiobooks)** dans l'esprit de la suite *arr (successeur moderne et actif de Readarr). Bindery est conçu comme un **gestionnaire d'acquisition et de bibliothèque *metadata-first*** : il orchestre la veille d'auteurs/séries, la recherche sur indexeurs, le téléchargement, la validation post-téléchargement, le renommage/classement et la livraison vers des lecteurs tiers (Calibre, Audiobookshelf, Grimmory, BookOrbit, Kavita, Komga, Storyteller, liseuses OPDS), **sans** être lui-même un lecteur ebook, un lecteur audio, un transcodeur ou un outil de conversion de formats (`README.md`, `docs/ROADMAP.md`).
- **Licence** : **MIT** avec politique stricte d'absence de dépendances copyleft (GPL/AGPL) dans le binaire distribué et le bundle JS de production — vérifiée automatiquement en CI via `tools/licensegen/main.go` et `THIRD_PARTY_LICENSES.md` (notamment réécriture interne de FuzzyWuzzy/WRatio et Jaro-Winkler en Go pur dans `internal/textutil/`).

### 1.2 Stack Technique Complète
- **Backend** (`go.mod`) :
  - **Go 1.26.0** (toolchain `go1.26.12`), compilation 100 % statique sans CGO (`CGO_ENABLED=0`, `Dockerfile`, `Makefile`).
  - **Routeur HTTP** : `github.com/go-chi/chi/v5`.
  - **Base de données** : SQLite embarqué en pur Go via `modernc.org/sqlite` (aucune dépendance C/libsqlite3).
  - **Planificateur** : `github.com/robfig/cron/v3` (`internal/scheduler/`).
  - **Inspection de tags audio** : `github.com/dhowden/tag` (`internal/importer/audiotag.go`).
  - **Authentification & Crypto** : `github.com/coreos/go-oidc/v3` + `golang.org/x/oauth2` (OIDC/PKCE), `golang.org/x/crypto/argon2` (hashage de mots de passe Argon2id), `golang.org/x/text` (normalisation Unicode NFC/NFD, translittération).
  - **Métriques & Observabilité** : `github.com/prometheus/client_golang` (`internal/metrics/`), `log/slog` structuré JSON (`cmd/bindery/main.go`, `internal/logbuf/`).
  - **Utilitaires** : `github.com/google/uuid`, `golang.org/x/time/rate`.
- **Frontend** (`web/package.json`) :
  - **React 19.3** + **TypeScript 6** + **Tailwind CSS 4** + **Vite 8** + **React Router 8** + **i18next 27** (`react-i18next`, `i18next-browser-languagedetector`).
  - **Tests frontend** : Vitest 4 + Testing Library + jsdom.
  - **Embarquement statique** : Le build `web/dist/` est compilé directement dans le binaire Go via `//go:embed` (`internal/webui/embed.go`).

### 1.3 Architecture Runtime & Modèle de Concurrence
- **Binaire unique autonome** (`cmd/bindery/main.go`) :
  - Serveur HTTP unique écoutant sur `BINDERY_PORT` (défaut `8090`, bind `BINDERY_BIND_ADDRESS` défaut `""` / toutes interfaces) avec `ReadHeaderTimeout: 10s`, `IdleTimeout: 120s`, `MaxHeaderBytes` standard.
  - Support complet du sous-chemin inverse-proxy `BINDERY_URL_BASE` (ex. `/bindery`) via `http.StripPrefix`, avec réécriture dynamique de `<base href>` et génération de `/__bindery_base.js` (script externe compatible avec une CSP stricte `script-src 'self'`, sans script inline, `internal/webui/`).
- **Architecture SQLite à double pool** (`cmd/bindery/main.go`, `internal/db/`, `internal/api/queue_read_pool.go`) :
  - **Pool d'écriture unique** : `SetMaxOpenConns(1)` sur `bindery.db` en mode **WAL** (`_pragma=journal_mode(WAL)`, `_pragma=synchronous(NORMAL)`, `_pragma=busy_timeout(5000)`, `_pragma=foreign_keys(ON)` passé dans le DSN afin d'être garanti sur chaque connexion). Permissions strictes `0600` sur le fichier DB.
  - **Pool de lecture seule séparé** (`db.OpenReadPool`, 4 connexions en `mode=ro&query_only=ON`) : dédié aux routes fortement pollées (file de téléchargement `/api/v1/queue`, vérifications de session/utilisateur par requête) afin qu'un scan/import/refresh long ne bloque jamais l'interface ou les sondes de santé.
  - **Sauvegardes hors pool principal** : `VACUUM INTO` ouvre sa propre connexion SQLite `mode=ro` dédiée (`internal/backup/backup.go`) pour ne pas bloquer le pool applicatif sur les grosses bases.
  - **Restauration sécurisée à froid** : staging vers `<db>.restore-pending` + échange au redémarrage avant ouverture du pool (`internal/api/backup.go`, `internal/db/`).
- **Pile de Middlewares HTTP** (`cmd/bindery/middleware_stack.go`, `cmd/bindery/main.go`) :
  - `TrustedRealIP` (extraction de l'IP client réelle uniquement depuis `BINDERY_TRUSTED_PROXY` CIDR) → `SecurityHeaders` (CSP, HSTS, XFO, nosniff, Referrer-Policy) → `HostCheck` (anti-DNS-rebinding en modes `disabled`/`local-only` via `BINDERY_ALLOWED_HOSTS`) → `Recoverer` (capture des panics sans fuite de stacktrace) → `MaxBody` (limitation de taille par route) → `AuthMiddleware` → `RestrictRequester` (allowlist stricte pour le rôle `requester`) → `CSRFMiddleware` (double-submit cookie + `X-Requested-With: bindery-ui`).
- **Arrêt gracieux en deux fenêtres sérielles** (`cmd/bindery/main.go`, `internal/jobs/`) :
  - Fenêtre 1 : `BINDERY_SHUTDOWN_GRACE` (défaut `10s`) pour drainer les requêtes HTTP actives.
  - Fenêtre 2 : `BINDERY_JOBS_DRAIN_GRACE` (défaut `15s`) pour laisser les goroutines détachées enregistrées dans `internal/jobs` (imports, notifications, refreshs) terminer proprement. Total `25s`, calibré sous le `terminationGracePeriodSeconds: 30` par défaut de Kubernetes.
- **Sous-commandes CLI du binaire `bindery`** (`cmd/bindery/main.go`, `cmd/bindery/dbcheck.go`) :
  - `bindery` (serveur par défaut)
  - `bindery healthcheck` (sonde autonome HTTP contre `127.0.0.1:<port><urlBase>/api/v1/health`, utilisée par Docker `HEALTHCHECK` car l'image distroless ne contient ni `curl` ni `wget`)
  - `bindery db-check` (rapport des violations `PRAGMA foreign_key_check` + `integrity_check`)
  - `bindery db-repair --yes` (sauvegarde automatique puis réparation des références orphelines ; également pilotable au démarrage par `BINDERY_DB_FK_CHECK=report|repair`)
  - `bindery migrate readarr <path>` et `bindery migrate csv <path>`
  - `bindery reconcile-series` (réconciliation CLI des liens de séries)
- **Binaires auxiliaires dans le dépôt** :
  - `cmd/telemetry-server/` : serveur récepteur des pings anonymes quotidiens (`api.getbindery.dev`).
  - `cmd/discord-stats/` : binaire CronJob de renommage de salons de statistiques Discord.
- **Packaging & Déploiement** (`Dockerfile`, `charts/bindery/`, `docs/DEPLOYMENT.md`) :
  - Image Docker **`gcr.io/distroless/static-debian13:nonroot`** (UID/GID `65532`, sans shell, sans `gosu` ; `BINDERY_PUID`/`BINDERY_PGID` servent uniquement de garde-fou de vérification au démarrage).
  - Multi-arch Docker (`linux/amd64`, `linux/arm64`), binaires GoReleaser (Linux `amd64/arm64/armv7/armv6`, macOS `amd64/arm64`, Windows `amd64/arm64`) avec provenance SLSA et SBOM SPDX.
  - **Chart Helm complet** (`charts/bindery/`) conforme aux `PodSecurityStandards: restricted` (`readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `capabilities.drop: [ALL]`), avec `Ingress` / Traefik `IngressRoute`, `NetworkPolicy`, `ServiceMonitor`, `PrometheusRule`, ConfigMap dashboard Grafana (`charts/bindery/dashboards/bindery.json`), hook `postsync-smoke.yaml`, et `log-alert-cronjob.yaml`.
  - Support documenté Unraid (détection auto `HOST_OS=Unraid`), AUR, systemd, Docker Compose.

---

## 2. Modèle de Domaine & Entités

Le schéma SQLite est géré par **137 migrations SQL séquentielles** embarquées dans `internal/db/migrations/` (numérotées jusqu'à `145_request_language.sql`, avec nettoyage explicite des anciennes tables obsolètes : `tags` et `author_tags` supprimées en `049_drop_tags.sql` ; `custom_formats` supprimée en `129_drop_custom_formats.sql`).

### 2.1 Entités Principales du Catalogue & Architecture Works / Editions / Dual-Format Slots
Bindery adopte un modèle hiérarchique **Author → Book (Work) → Editions (1:N) + BookFiles (1:N)** couplé à **deux emplacements (slots) de médias indépendants sur un même livre** (`ebook` et `audiobook`) :

1. **`authors`** (`internal/models/author.go`, `internal/db/migrations/`) :
   - Champs clés : `id`, `user_id` (multi-tenancy), `foreign_id` (identifiant canonique préfixé par provider : nu `OL...A` pour OpenLibrary, `hc:`, `gb:`, `dnb:`, `nb:`, `bnf:`, `calibre:`, `abs:`, `manual:`), `metadata_provider`, `name`, `sort_name`, `description`, `image_url`, `monitored` (booléen **maître** qui prime sur le suivi individuel des livres), `monitor_mode` (`all` | `future` | `latest` | `none` | `series`), `monitor_latest_count` (int), `monitor_new_items` (`all` | `none`), `root_folder_id`, `quality_profile_id`, `metadata_profile_id`, `media_type` (`ebook` | `audiobook` | `both`), `preferred_narrators` (JSON liste de narrateurs favoris), `edition_preference` (`""` | `prefer_unabridged` | `require_unabridged`), `ratings_count`, `average_rating`, `disambiguation`, `image_attribution` / `bio_attribution` (attribution CC Wikidata/Wikimedia/Wikipedia), `last_synced_at`, `created_at`, `updated_at`.
   - Tables associées :
     - **`author_aliases`** : noms alternatifs/pseudonymes utilisés pour le matching de releases et de fichiers.
     - **`author_identifiers`** : table de correspondance multi-providers (`author_id`, `provider`, `foreign_id` — unique par `(user_id, provider, foreign_id)` depuis la migration `130`).
     - **`author_monitored_series`** : liste des séries suivies lorsque `monitor_mode = 'series'`.

2. **`books` (Works)** (`internal/models/book.go`) :
   - Champs clés : `id`, `user_id`, `author_id`, `foreign_id`, `metadata_provider`, `title`, `sort_title`, `subtitle`, `description`, `image_url`, `release_date`, `page_count`, `language` (code ISO normalisé), `genres` (JSON array), `ratings_count`, `average_rating`, `asin`, `narrator`, `duration_seconds`, `monitored` (bool), `excluded` (bool — **indépendant** de `monitored`, permet d'exclure un titre/doublon/coffret du catalogue actif sans le supprimer définitivement), `status` (enum réduit à **`wanted`**, **`imported`**, **`skipped`** depuis la migration `082`), `media_type` (**`ebook`**, **`audiobook`**, **`both`**), **`ebook_file_path`**, **`audiobook_file_path`**, `file_path` (champ legacy maintenu pour compatibilité), **`locked_fields`** (JSON liste des champs verrouillés contre tout écrasement lors des refreshs : `title`, `description`, `genres`, `language`, `releaseDate`, `narrator`, `durationSeconds`, `asin`), `last_searched_at`, `created_at`, `updated_at`.
   - **Slots Ebook vs Audiobook** : Un livre en `media_type = 'both'` satisfait indépendamment ses deux emplacements (`ebook_file_path` et `audiobook_file_path`). Il reste recherchable pour le format manquant tant que les deux slots ne sont pas remplis ; la recherche, le scoring, le renommage, le dossier d'import/drop et le suivi d'upgrade s'exécutent par slot.
   - Tables associées :
     - **`book_files`** (`internal/models/book_file.go`) : relation 1:N par livre (`id`, `book_id`, `format` = `ebook` | `audiobook`, `file_path`, `size_bytes`, `size_known`). Permet de conserver **plusieurs formats d'ebook côte à côte** (ex. EPUB + PDF + AZW3) avec un ordre de préférence fixe pour le téléchargement/OPDS (`EPUB > KEPUB > AZW3 > MOBI > PDF`, `internal/calibre/format_preference.go`, `internal/api/files.go`).
     - **`book_identifiers`** : identifiants croisés multi-providers (unique globalement sur l'instance).
     - **`book_search_holds`** : gel temporaire de la recherche automatique pour les livres à date de sortie future (utilisé par le monitoring de séries).
     - **`book_series_exclusions`** : exclusions explicites empêchant la ré-association automatique d'un livre à une série lors des syncs.

3. **`editions`** (`internal/models/edition.go`) :
   - Relation 1:N avec `books` (`book_id`, `foreign_id`, `title`, `isbn10`, `isbn13`, `asin`, `publisher`, `publish_date`, `page_count`, `language`, `format`, `image_url`, `is_primary`, `narrator`, `duration_seconds`, **`locked_fields`** JSON : `publisher`, `publishDate`, `isbn13`, `isbn10`, `asin` depuis la migration `135`).

4. **`series` & Relations Séries** (`internal/models/series.go`) :
   - **`series`** : `id`, `user_id`, `title`, `description`, `foreign_id`, `metadata_provider`, `slug`.
   - **`series_books`** : liaison N:N (`series_id`, `book_id`, `position` string supportant décimales/sous-tomes ex. `"1.5"`, `source`).
   - **`series_aliases`** : noms alternatifs de séries pour éviter les doublons à l'import.
   - **`series_hardcover_links`** : liaison explicite vers le catalogue de série Hardcover (`hardcover_id`, `slug`, `last_checked_at`).
   - **`series_monitoring`** : configuration de veille de série (`series_id`, `mode` = `upcoming` | `all`, `media_type`, `quality_profile_id`, `enabled`).

### 2.2 Entités d'Acquisition, Qualité & Téléchargement
- **`indexers`** (`internal/models/indexer.go`) : `id`, `name`, `protocol` (`newznab` | `torznab`), `base_url`, `api_key`, `categories` (JSON ints), `include_parent_categories` (bool), `priority`, `enabled`, `enable_rss`, `enable_automatic_search`, `enable_interactive_search`, `freeleech_only` (bool), `daily_query_limit` (int), `seed_ratio` (float), `seed_time_minutes` (int), `inactive_seed_time_minutes` (int), `download_client_id` (épinglage optionnel vers un client précis), `prowlarr_instance_id`, `prowlarr_indexer_id`, `seed_limits_source`, état d'échec/cooldown (`last_error`, `last_error_at`, `last_success_at`, `consecutive_failures`).
- **`indexer_query_counts`** : compteurs horaires glissants sur 24h par indexeur pour faire respecter `daily_query_limit`.
- **`prowlarr_instances`** (`internal/models/prowlarr.go`) : instances Prowlarr synchronisées (`name`, `base_url`, `api_key`, `sync_categories`, `last_synced_at`, `enabled`).
- **`download_clients`** (`internal/models/download_client.go`) : 7 implémentations (`sabnzbd`, `nzbget`, `qbittorrent`, `transmission`, `deluge`, `rtorrent`, `slskd`), `host`, `port`, `use_ssl`, `url_base`, `username`, `password`, `api_key`, `category`, `category_audiobook`, `priority`, `enabled`, `enabled_for_books`, `enabled_for_audiobooks`, `remove_on_import`, `path_remap` (JSON mappings distant→local).
- **`downloads`** (`internal/models/download.go`, `internal/models/download_state.go`) :
  - **Machine à états strictement typée à 11 états** avec matrice explicite `validTransitions` :
    - `grabbed` → `downloading` → `completed` → `importPending` → `importing` → `imported`
    - États d'exception/attente : `failed`, `importFailed`, `importBlocked`, `importExternal`, `importHeld` (utilisé par le *pair gating* Storyteller).
  - Colonnes clés : `book_id`, `author_id`, `client_id`, `external_id` (hash torrent/nzo_id/slskd token), `indexer_id`, `title`, `protocol`, `format`, `size_bytes`, `progress`, `status`, `error_message`, `download_path`, `release_guid`, `release_url`, `is_upgrade` (bool), `import_manual` (bool), `held_payload` (JSON pour `importHeld`), `stalled_since`, `created_at`, `updated_at`.
- **`pending_releases`** (`internal/models/pending_release.go`) : releases retenues par un `DelayProfile` ou par `freeleechOnly`, avec `release_at` et JSON sérialisé de la release.
- **`drop_placements`** : suivi des fichiers déposés dans les dossiers externes (`external` mode) et nettoyage/audit.
- **`quality_profiles`** (`internal/models/quality_profile.go`) : `id`, `name`, `media_type`, `formats` (JSON ordonné par priorité décroissante), `min_size_mb`, `max_size_mb`, `upgrade_allowed` (bool — actif pour ebooks), `cutoff` (format cible d'arrêt d'upgrade), `remove_replaced` (bool — suppression de l'ancien fichier après upgrade ebook), `is_default`.
- **`metadata_profiles`** (`internal/models/metadata_profile.go`) : `id`, `name`, `languages` (JSON codes ISO autorisés), `min_popularity`, `skip_missing_date`, `skip_missing_isbn`, `skip_parts_and_sets`, `skip_series_secondary`, `allowed_languages_only`, `is_default`.
- **`delay_profiles`** (`internal/models/delay_profile.go`) : `id`, `name`, `order_index`, `preferred_protocol` (`usenet` | `torrent`), `usenet_delay_minutes`, `torrent_delay_minutes`, `bypass_if_highest_quality`, `enable_usenet`, `enable_torrent`.
- **`blocklist`** (`internal/models/blocklist.go`) : `id`, `user_id`, `book_id`, `author_id`, `source_title`, `protocol`, `indexer`, `release_guid`, `reason`, **`scope`** (`book` vs `release` global, migration `120`), `created_at`.

### 2.3 Entités Utilisateurs, Requêtes, Historique, Recommandations & Intégrations
- **`users`** (`internal/models/user.go`) : `id`, `username`, `password_hash` (Argon2id PHC ou vide si SSO/proxy), `role` (`admin` | `user` | `requester`), `email`, `oidc_subject`, `oidc_issuer`, `session_epoch` (incrémenté à chaque changement/reset de mot de passe pour révoquer tous les cookies existants), `auto_approve_requests` (tri-state NULL/0/1), `auto_approve_daily_limit` (int), `created_at`, `updated_at`.
- **`session_revocations`** : denylist de hashes SHA-256 des payloads de cookies explicitement déconnectés, purgée automatiquement après expiration (`internal/auth/session.go`).
- **`requests`** (`internal/models/request.go`) : `id`, `user_id`, `kind` (`book` | `author`), `foreign_id`, `title`, `author_name`, `media_type`, `language` (migration `145_request_language.sql`), `status` (`pending` | `approved` | `denied` | `available`), `note`, `reviewer_id`, `review_note`, `book_id`, `author_id`, `created_at`, `updated_at`.
- **`root_folders`** : `id`, `user_id`, `path`, `name`, `media_type` (`ebook` | `audiobook` | `both`), `is_default`.
- **`settings`** : table clé/valeur persistante régie par un registre centralisé (`internal/api/settings_registry.go`) définissant types, valeurs par défaut, bornes de validation et masquage de secrets.
- **`history`** (`internal/models/history.go`) : journal d'événements immuable (`grabbed`, `bookImported`, `bookUpgraded`, `downloadFailed`, `bookFileDeleted`, `bookLanguageCorrected`, `importRejected`, etc.) avec `data` JSON et redaction automatique des secrets (`internal/api/history_redact.go`).
- **`logs`** : persistance SQLite des logs structurés (`level`, `message`, `fields`, `timestamp`) avec purge automatique par rétention (`log-trim`), en complément du ring-buffer mémoire (`internal/logbuf/ring.go`).
- **`notifications`** & **`notification_deliveries`** : webhooks configurés + boîte d'envoi (*outbox*) persistante SQLite avec tentatives, backoff et journal consultable en UI (`internal/notifier/outbox.go`).
- **`import_lists`** & **`import_list_exclusions`** : listes Hardcover synchronisées + œuvres/auteurs exclus.
- **`recommendations`**, **`recommendation_dismissals`**, **`recommendation_author_exclusions`** : moteur de recommandations (`internal/recommender/`).
- **`unmatched_units`** : fichiers/dossiers trouvés lors du scan de bibliothèque mais non rattachés à un livre du catalogue (adoption UI).
- **Tables d'intégration et de traçabilité (avec rollback)** :
  - **Calibre** : `calibre_import_runs`, `calibre_entity_snapshots`, `calibre_provenance`, `calibre_deliveries`.
  - **Audiobookshelf & BookOrbit** : `abs_import_runs`, `abs_import_run_entities`, `abs_provenance`, `abs_metadata_conflicts`, `abs_review_queue`, `abs_series_match_state`, `import_item_progress`.
  - **Grimmory** : `grimmory_pushes`.

---

## 3. Formats Médias Supportés & Traitement Fichiers

### 3.1 Formats & Extensions Supportés
- **Tokens de qualité / profils reconnus** (`internal/indexer/release.go`) :
  - **Ebooks** : `epub`, `azw3`, `azw`, `mobi`, `pdf`, `djvu`, `cbr`, `cbz`, `fb2`, `lit`, `rtf`, `txt`.
  - **Audiobooks** : `m4b`, `m4a`, `flac`, `mp3`, `ogg`.
- **Extensions de fichiers suivies sur disque** (`internal/models/book_path.go`) :
  - Ebooks : `.epub`, `.mobi`, `.azw3`, `.azw`, `.pdf`, `.djvu`, `.cbr`, `.cbz`, `.fb2`, `.lit`, `.txt`, `.rtf`.
  - Audiobooks : `.mp3`, `.m4a`, `.m4b`, `.flac`, `.ogg`, `.opus`.
  - Spécificité import Calibre (`internal/calibre/reader.go`) : accepte également `.prc`, `.kepub`, `.aac`, tout en ignorant explicitement `.original_epub` et `.kfx`.
- **Seuil minimal de plausibilité ebook** : `MinPlausibleEbookBytes = 4 KiB` (`internal/importer/plausible.go`) pour écarter les fichiers tronqués, stubs HTML d'erreur ou placeholders vides.
- **Aucune conversion ni transcodage** : Bindery ne convertit **pas** les ebooks (pas d'invocation de `ebook-convert` / `kepubify`) et ne transcode/fusionne **pas** les audiobooks en M4B (pas d'`ffmpeg`), conformément à son périmètre documenté (`README.md`, `docs/ROADMAP.md`).

### 3.2 Détection par Magic Bytes (`formatsniff`)
Pour prévenir les faux formats (ex. fichier `.epub` contenant un PDF ou une archive corrompue), `internal/importer/formatsniff/formatsniff.go` lit les 512 premiers octets et détecte le format réel avant de se rabattre sur l'extension :
- `%PDF` → `pdf`
- `BOOKMOBI` à l'offset `0x3C` → `mobi` / `azw`
- `AT&TFORM` → `djvu`
- `fLaC` → `flac`
- `OggS` → `ogg` / `opus`
- `ID3` ou synchro de trame MPEG `0xFF 0xE0` → `mp3`
- Box ISO BMFF `ftyp` (`M4B ` vs `M4A`) → `m4b` / `m4a`
- `PK\x03\x04` + vérification `application/epub+zip` → `epub`

### 3.3 Inspection des Métadonnées Embarquées (Lecture Seule)
Bindery **ne modifie jamais** les tags internes des fichiers audio ou ebook (principe strict *read-only* afin de préserver les hardlinks et le seeding torrent). Il lit en revanche les métadonnées embarquées pour l'adoption, l'import manuel, la validation de contenu et la détection de langue/couverture :
- **EPUB** (`internal/importer/epubmeta.go`) : parse le conteneur `META-INF/container.xml` puis l'OPF XML (`dc:title`, `dc:creator`, `dc:language`, ISBN, couverture référencée dans le manifeste OPF — limite de sécurité de 4 MiB par entrée ZIP pour prévenir les abus mémoire).
- **Kindle MOBI / AZW / AZW3** (`internal/importer/kindlemeta.go`) : décodeur binaire natif PalmDB + Record0 + en-têtes EXTH (extraction du titre, de l'auteur, de l'ISBN, de la langue et de la couverture embarquée !).
- **Audio (MP3, M4B, M4A, FLAC, OGG, OPUS)** (`internal/importer/audiotag.go`, via `dhowden/tag`) : extrait `Title`, `Album`, `Artist`, `AlbumArtist`, `Composer`, **ASIN** (depuis atomes libres MP4 ou trames ID3 `TXXX`), et **Langue** (`TLAN`, `TLA`, `LANGUAGE`, `TXXX`). Inclut un wrapper de récupération de `panic` contre les fichiers hostiles/corrompus et un filtre écartant les crédits de narrateur lorsqu'il identifie l'auteur.
- **PDF** : volontairement **aucune** inspection de métadonnées embarquées pour le *content check* (explicitement documenté dans le code et `docs/`).
- **Extraction de couvertures embarquées** (`internal/importer/filecover.go`) : utilisé en fallback par le scan de bibliothèque lorsque le provider de métadonnées ne fournit pas de couverture.

### 3.4 Validation Post-Téléchargement (Format, Langue & Contenu)
Avant d'importer un téléchargement dans la bibliothèque (`internal/importer/`):
1. **Contrôle de format** : compare le format réel détecté par `formatsniff.Detect` au profil de qualité autorisé (bloque les fakes/formats interdits).
2. **Contrôle de langue** (`internal/importer/language_enforcement.go`, `language_enforcement_audio.go`) :
   - Vérifie `dc:language` (EPUB/Kindle) ou réalise un **vote majoritaire sur jusqu'à 50 pistes audio** (audiobooks) contre les langues autorisées par le profil de métadonnées de l'auteur (ou la langue verrouillée sur le livre).
   - En cas de non-conformité : bloque l'import, ajoute la release en `blocklist` avec `scope = 'book'` et relance une recherche automatique.
   - Si la langue embarquée est autorisée mais diverge de celle indiquée par le provider, Bindery corrige la langue du livre et journalise un événement `bookLanguageCorrected`.
3. **Contrôle d'intégrité de contenu (*Content Check*)** (`internal/importer/content_check.go`, `content_check_audio.go`) :
   - Paramétrable séparément pour `import.ebook.content_check` et `import.audiobook.content_check` : `off` | `warn` (défaut) | `block`.
   - **Durcissements automatiques** : les téléchargements **Soulseek (`slskd`)** forcent le mode `block` (sauf si réglé explicitement sur `off`) ; les **upgrades d'ebook** forcent un blocage strict même en mode `warn` afin de ne jamais écraser un bon livre par un mauvais fichier.
   - Compare titre + auteur embarqués (en tenant compte des `author_aliases`, des autres livres du même auteur pour détecter une confusion de tome, et des règles de volume strictes `internal/importer/volume.go`). Borne l'échantillonnage à 20 fichiers pour les ebooks et 500 pistes / budget 30s pour les audiobooks.
4. **Filtrage des artefacts de téléchargement** (`internal/importer/download_artifacts.go`, `move.go`, `hardlink.go`) : exclut systématiquement les fichiers reçus/réparation (`.par2`, `.nfo`, `.sfv`, `.nzb`, `.txt` parasites, reçus clients) afin qu'ils n'entrent jamais dans la bibliothèque.

### 3.5 Extraction ZIP Usenet Durcie (`zip_extract.go`)
- Optionnelle (`import.extract_zip`, désactivée par défaut, `internal/importer/zip_extract.go`).
- Limitée strictement aux clients **Usenet** (SABnzbd / NZBGet) — jamais sur les torrents pour ne pas casser le seeding.
- **Sécurité anti-zip-bomb & anti-traversal** : utilise `os.Root` (sandbox de chemin noyau Go), confirmation TOCTOU du dossier, création `O_EXCL`, plafond de **20 archives**, **2 000 entrées**, **2 000 répertoires**, **profondeur 32**, **4 GiB extraits au total**, **2 GiB par entrée**, **ratio de compression max 100x**, réserve obligatoire de **64 MiB d'espace libre**, timeout **10 minutes**, extraction à **1 niveau uniquement** (pas d'archives imbriquées), fichier marqueur `.bindery-extracted-zip`, et **rollback complet** en cas d'échec ou si aucun livre n'est trouvé.
- Les archives **RAR / 7z** ne sont volontairement pas extraites par Bindery (délégué à `unpackerr` ou au client Usenet).

### 3.6 Stratégies de Placement, Renommage, Sidecar OPF & Permissions
- **Modes d'import** (`internal/api/settings_registry.go`, `internal/importer/`) :
  - `auto` (défaut) : **hardlink** sur le même système de fichiers (torrents), sinon **copy** ; **move** pour Usenet.
  - `hardlink` : hardlink strict.
  - `copy` : copie systématique.
  - `move` : déplacement (avec copie + vérification + suppression si cross-FS).
  - `external` : dépôt dans un **Drop Folder** externe destiné à un gestionnaire tiers (ex. Calibre-Web-Automated, Storyteller), avec disposition `flat` ou `templated`, mode `copy` ou `hardlink`, possibilité de configurer indépendamment `import.audiobook.mode` et `import.audiobook.drop_folder`, et **Pair Gating** (`import.drop_pair_gating` + `import.drop_pair_gating_timeout_hours`, défaut **72h**, `internal/importer/scanner_pair_gating.go`) qui retient le premier format arrivé en état `importHeld` jusqu'à réception du format jumeau (ebook + audiobook) pour les déposer ensemble (idéal pour **Storyteller**).
- **Aplatissement multi-disques audiobooks** (`import.audiobook.flatten_multi_disc`, `internal/importer/flatten.go`) : fusionne les sous-dossiers `CD1/`, `Disc 2/` dans un dossier unique numéroté en mode `copy`/`hardlink`.
- **Templates de renommage & Réorganisation** (`internal/importer/renamer.go`, `docs/File-Naming-Wiki.md`) :
  - 3 templates configurables : `naming.bookTemplate`, `naming_template_audiobook`, `naming.audiobook_file_template`.
  - Tokens supportés : `{Author}`, `{SortAuthor}`, `{Title}`, `{Year}`, `{Series}`, `{SeriesNumber}`, `{Lang}`, `{ASIN}`, `{Genre}`, `{Narrator}`, `{ext}`, `{Part}`.
  - Modificateurs avancés : valeur par défaut `{Token:default}`, zéro-padding `{SeriesNumber:2}`, groupes conditionnels `{ ({Year}) }` (supprimés proprement si le token est vide), suppression automatique des niveaux de dossiers vides, troncature sécurisée à **214 octets** par segment de chemin (UTF-8 safe pour Linux/ext4/ecryptfs), gestion des noms/points réservés Windows, suffixe de collision ` (2)`.
  - **Reorganize Preview & Apply** (`internal/api/reorganize.go`) : prévisualisation exacte des déplacements avant exécution aux portées **Livre**, **Auteur** ou **Bibliothèque entière**, avec garde de confirmation en mode `external`.
- **Sidecar `metadata.opf` façon Calibre** (`import.write_opf_sidecar`, `internal/importer/opfsidecar.go`) : écriture atomique (`.tmp` + `rename`) avec marqueur `bindery:generator`, respecte et ne touche jamais aux fichiers `metadata.opf` tiers déjà présents, et nettoie automatiquement les sidecars orphelins lors d'une réorganisation ou suppression.
- **Permissions POSIX** (`internal/dirperm/`, `BINDERY_DIR_MODE`) : `0700`, `0750` (défaut), `0755`, ou `inherit` (délégation aux ACL POSIX par défaut). Fichiers créés en `0666` soumis au umask/ACL.

---

## 4. Ingestion, Scan, Surveillance & Import

### 4.1 Philosophie *Metadata-First* & Scan de Bibliothèque
- **Pas de watcher temps réel (`fsnotify`)** : Bindery suit une approche *metadata-first* (les auteurs et livres sont d'abord suivis dans la base) complétée par un scan planifié (`scan-library`, intervalle par défaut **6h**, désactivable/configurable) ou déclenché à la demande (`POST /api/v1/system/scan`, `internal/api/scan_walk.go`, `internal/importer/`).
- **Règles d'exclusion du scan** :
  - Support du fichier marqueur **`.binderyignore`** dans tout sous-répertoire.
  - Exclusion automatique des répertoires système/NAS/sync (`@eaDir`, `.stversions`, `.zfs`, `#recycle`, `.Trash*`, etc.) et des dossiers de téléchargement connus des clients configurés.
- **Actions du scan** :
  - Réconcilie les fichiers présents sur disque avec le catalogue (marque les fichiers trouvés ou manquants).
  - Renseigne automatiquement la langue manquante et extrait la couverture embarquée si le livre n'en possède pas.
  - Recense tout fichier/dossier non reconnu dans **`unmatched_units`** (une unité logique par ebook ou par dossier/coffret multi-disques d'audiobook) pour révision dans l'interface d'adoption.

### 4.2 Adoption de Bibliothèque ("In your library", `/import`)
Implémenté côté backend dans `internal/api/adoption.go`, `adoption_adopt.go`, `adoption_undo.go` et côté UI dans `web/src/pages/import/AdoptionView.tsx` :
- Regroupement et facettes de filtrage (format, auteur deviné, dossier, statut ignoré).
- Proposition automatique de correspondances contre le catalogue et les providers, avec extraction d'indice de série explicite depuis le chemin (`seriesHint`, ex. `Discworld #8 - ...`).
- **Adoption atomique CAS (*Compare-And-Swap*)** + bouton **`Undo`** exact permettant d'annuler une adoption mal choisie.
- Possibilité d'ignorer individuellement ou en masse (*bulk ignore*) des unités non pertinentes.

### 4.3 Import Manuel & En Masse ("From a folder", `/import`)
Implémenté dans `internal/api/manual_import*.go` et `web/src/pages/import/FolderImportView.tsx` :
- **Explorateur de dossiers confiné** : n'autorise que les `root_folders`, les dossiers de téléchargement des clients et la liste blanche explicite `import.source_folders` (jusqu'à **32 dossiers** configurables, sécurité anti-path-traversal `internal/api/path_safety.go`).
- Extraction automatique d'ASIN depuis les tags audio et les noms de fichiers/dossiers.
- **Job de proposition en masse "Match all"** (`POST/GET/DELETE /api/v1/queue/manual-import/match-all`) : analyse en tâche de fond tous les fichiers d'un dossier et propose les associations auteur/livre/format.
- Import unitaire ou par lot, avec création à la volée de livres non suivis si absents (plafonné à 5 nouveaux livres par requête pour éviter le spam provider).
- **Fix Match / Reassign** : permet de réaffecter un fichier déjà importé à un autre livre (sur place ou avec relocalisation et prévisualisation du chemin cible).
- **Match Download** : résout manuellement les téléchargements passés en `importFailed` ou `importBlocked` directement depuis la file d'attente.

### 4.4 Importateurs & Migrations Externes (7 Sources Supportées)
1. **Migration Readarr (`readarr.db`)** (`internal/migrate/readarr.go`, UI `Settings > Import` + CLI `bindery migrate readarr <path>`) :
   - Importe les **auteurs** (ré-identifiés auprès du provider de métadonnées primaire configuré), les **indexeurs**, les **clients de téléchargement** (6 types avec validation SSRF), la **blocklist**, puis lance un backfill asynchrone du catalogue.
2. **Import Goodreads CSV** (`internal/migrate/goodreads_csv.go`, `web/src/pages/settings/GoodreadsImportSection.tsx`) :
   - Workflow asynchrone en **2 phases** : prévisualisation + validation (*commit*).
   - Filtrage par étagères Goodreads (`to-read`, `read`, `currently-reading`, étagères personnalisées).
   - Nettoyage automatique du format Excel `="ISBN"` et tolérance BOM UTF-8.
3. **Import CSV d'auteurs** (`internal/migrate/csv.go`, UI + CLI `bindery migrate csv <path>`) :
   - Résolution asynchrone en arrière-plan avec coupe-circuit en cas de quota atteint ou de panne du provider.
4. **Import Calibre (`metadata.db`)** (`internal/calibre/importer.go`, `import_rollback.go`, `docs/Calibre-Integration-Wiki.md`) :
   - Lecture en **mode strictement read-only** de `metadata.db`.
   - Traçabilité complète par exécution (`calibre_import_runs`), instantanés avant modification (`calibre_entity_snapshots`) et table de provenance (`calibre_provenance`).
   - **Rollback complet (prévisualisation + exécution)** permettant d'annuler un import Calibre.
   - Copie des `cover.jpg` Calibre dans le magasin permanent de couvertures de Bindery (`covers/`), déduplication des séries vers les séries existantes, synchronisation au démarrage et toutes les 24h (`calibre-sync`).
5. **Import Audiobookshelf (ABS)** (`internal/abs/`, `docs/ABS-Import-Wiki.md`) :
   - Import séquentiel multi-bibliothèques (rejette explicitement les bibliothèques ABS de type **podcast**).
   - Remapping de chemins ABS→Bindery, **reprise sur point de contrôle (*checkpoint resume*)** après redémarrage, provenance (`abs_provenance`), **file de révision (`abs_review_queue`)** réservée aux correspondances ambiguës, **interface de résolution des conflits de métadonnées (`abs_metadata_conflicts`)**, liaison de séries Hardcover avec cache d'échecs de **30 jours** (`abs_series_match_state`), et **rollback complet (preview + execute)**.
6. **Import BookOrbit** (`internal/bookorbit/`, `docs/BookOrbit-Import.md`) :
   - Connexion via clé API en lecture seule (préfixe `bok_`).
   - Réutilise le moteur ABS avec validation stricte de schéma avant écriture, progression reprise sur crash (`import_item_progress`), remapping de chemins, et bouton admin "Open in BookOrbit".
7. **Listes d'import Hardcover** (`internal/hardcoverlistsyncer/`, `internal/api/import_lists.go`) :
   - Synchronisation planifiée (intervalle configurable **1h à 168h**, défaut **24h**) de listes publiques/personnelles Hardcover avec gestion d'exclusions (`import_list_exclusions`), options `monitorNew`, `autoAdd` et `mediaType`.

---

## 5. Acquisition, Veille & Automatisation (*arr / Recherche / Requêtes)

C'est le **cœur fonctionnel de Bindery**, couvrant l'intégralité du cycle veille → recherche → scoring/décision → téléchargement → surveillance de file → retry/blocklist → validation → import → upgrade.

### 5.1 Suivi (Monitoring) d'Auteurs, de Séries & de Livres
- **Hiérarchie de suivi** (`internal/models/author.go`, `internal/models/book.go`) :
  - Le drapeau `author.monitored` **prime** sur `book.monitored` (un auteur non suivi ne déclenche pas de recherche auto).
  - Modes de suivi d'auteur (`monitorMode`) : `all` (tous les livres), `future` (sorties futures uniquement), `latest` (les `N` derniers titres via `monitorLatestCount`), `none`, et **`series`** (suivi sélectif par série via `author_monitored_series`).
  - Comportement face aux nouvelles parutions : `monitorNewItems` (`all` | `none`) et `author.monitor_on_book_add` (suivre automatiquement l'auteur ou non lors de l'ajout d'un livre unique).
  - Interrupteur global `autoGrab.enabled` (`internal/api/autograb_gate.go`) : permet de basculer toute l'instance en mode veille/catalogue sans téléchargement automatique.
- **Découverte automatique de nouvelles sorties d'auteurs** (`author-discovery`, `internal/api/author_discovery.go`, `internal/scheduler/`) :
  - Désactivée par défaut, cadence configurable de **24h à 720h** (tick horaire vérifiant l'échéance).
  - Détecte les nouveaux livres publiés pour les auteurs déjà synchronisés et émet un événement webhook **`bookAnnounced`** (sanitisé via `SafeText` contre les injections de mentions).
- **Monitoring dédié de séries** (`series-monitoring`, `internal/api/series_monitor.go`, `internal/scheduler/`) :
  - Désactivé par défaut, cadence configurable **24h à 720h**, deux modes par série : `upcoming` (prochains tomes) vs `all` (comblement complet de la série).
  - Pose des **`book_search_holds`** pour les tomes annoncés dont la date de sortie n'est pas encore atteinte afin d'éviter des recherches inutiles ou de faux grabs prématurés.
  - Détection et exclusion automatique des éditions scindées (*split-edition parts*, `skip_parts_and_sets`).

### 5.2 Moteur d'Indexeurs & Synchronisation Prowlarr
- **Protocoles supportés** (`internal/indexer/`, `internal/indexer/newznab/client.go`) :
  - **Newznab** (Usenet) et **Torznab** (BitTorrent) uniquement.
  - **Synchronisation Prowlarr native** (`internal/prowlarr/syncer.go`) : importe et synchronise automatiquement les indexeurs compatibles livres/audiobooks (y compris catégories non-standard `100xxx` comme MyAnonamouse/MAM via Prowlarr/Torznab !), propage les limites de seed (`seedRatio`/`seedTime`) avec suivi de provenance, ignore les indexeurs désactivés ou non-livres, et inclut un **garde-fou anti-effacement** si Prowlarr renvoie temporairement 0 correspondances.
  - **Non supporté nativement** : **aucun** support natif pour Anna's Archive, Z-Library, LibGen, IRC ou MyAnonamouse en direct (les bibliothèques fantômes et IRC sont explicitement hors périmètre dans `README.md` / `docs/ROADMAP.md` ; MAM s'utilise via Torznab/Prowlarr).
  - **Intégration Soulseek (`slskd`)** : voir section 5.4 — strictement réservée à la **recherche interactive et au grab manuel** (jamais d'auto-grab).
- **Exécution parallèle & résilience** (`internal/indexer/searcher.go`, `internal/indexer/cooldown.go`) :
  - Recherche en parallèle sur tous les indexeurs actifs avec **timeout global de 60s**, cache de connexions HTTP par client et cache de requêtes court.
  - Contrôles par indexeur : catégories personnalisées + option `includeParentCategories` (inclusion opt-in des catégories mères `7000`/`3000`), `priority`, **`freeleechOnly`** (les releases non-freeleech sont retenues en `pending_releases`), **`dailyQueryLimit`** (fenêtre glissante 24h par tranches horaires dans `indexer_query_counts`), **cooldown automatique sur rate-limit/erreur** avec backoff exponentiel progressif (**1h → 3h → 6h → 12h → 24h**), et **épinglage `downloadClientId`** permettant de router les grabs d'un indexeur précis vers un client de téléchargement précis.
- **Cascade de requêtes intelligente à 4 niveaux** (`internal/indexer/searcher.go`, `docs/search-design.md`) :
  - Cascade de variantes pour maximiser le rappel : requêtes ciblées (ISBN/ASIN/auteur+titre), variantes translittérées / script original / normalisation Unicode NFD, pliage des nombres en toutes lettres (*number-word folding*), variantes de marqueurs de volume (`Vol.`, `Tome`, `Book`, `#`), variantes d'apostrophes, seconde passe dédiée aux articles élidés français/italiens (`L'`, `D'`).
  - **Détection des flux pré-fabriqués (*canned feeds*)** : identifie et neutralise les indexeurs (ex. AudioBookBay/Jackett) qui retournent le flux récent générique lorsqu'une recherche ne donne rien.

### 5.3 Moteur de Décision, Filtrage, Scoring & Profils de Qualité
Implémenté dans `internal/decision/` (`decision.go`, `specs.go`, `edition_spec.go`) et `internal/indexer/` (`rank.go`, `quality_order.go`, `reject_words.go`) :
- **Spécifications de rejet/évaluation (`internal/decision/specs.go`)** :
  - **Filtre de contenu/bruit** : rejette les fragments Usenet, vidéos, jeux console et fichiers non-livres.
  - **Filtre de pertinence** : confronte la release au titre, à l'auteur, aux `author_aliases`, aux titres frères (*sibling titles* du même auteur pour éviter de grabber le mauvais tome) et à la position de série.
  - **Liste globale de mots rejetés** : `search.reject_words` (`internal/indexer/reject_words.go`).
  - **Filtre de langue** : basé sur le `MetadataProfile` de l'auteur + éventuel verrouillage de langue sur le livre, capable de détecter les tokens de langue collés (*glued language tokens*).
  - **`MultiBookPackSpec`** : détecte et rejette les packs multi-livres / intégrales pour la recherche d'un tome individuel.
  - **`DeadTorrentSpec`** : rejette les torrents à **0 seeder** lors des recherches automatiques (un grab manuel reste possible).
  - **`EditionAllowed`** : applique la préférence `prefer_unabridged` ou `require_unabridged` (`edition_spec.go`).
  - **`PreferredNarrators`** : favorise les narrateurs configurés sur l'auteur.
  - **`DelayProfileSpec`** : applique les délais par protocole (Usenet vs Torrent) et la règle `bypassIfHighestQuality`, garantissant le parking en `pending_releases` avant grab.
  - **`BlocklistedSpec`** : écarte toute release en blocklist (portée `book` ou `release` global).
  - **`AlreadyImportedSpec`** & **`EbookUpgrade`** : empêche les doublons déjà importés, ou autorise un **upgrade automatique d'ebook** (si `upgrade_allowed = true`, format strictement supérieur au format présent dans le `QualityProfile` et inférieur/égal au `cutoff`, avec option `remove_replaced`). *Note importante vérifiée dans le code* (`internal/scheduler/upgrade.go`, `internal/importer/upgrade.go`, `internal/decision/specs.go`) : les upgrades automatiques s'appliquent aux **ebooks uniquement** (pas aux audiobooks) ; la documentation `docs/API.md` (l. 935) comporte encore une note obsolète indiquant ces champs comme non lus alors que l'implémentation complète est active depuis la migration `122`.
- **Algorithme de Scoring Composite** (`internal/indexer/rank.go`) :
  - Rang du format dans le `QualityProfile` (`× 100`)
  - Pénalité d'inadéquation de type média (`-500`)
  - Bonus correspondance de langue
  - Tags d'édition : `RETAIL` (`+50`), `UNABRIDGED` (`+30`), `ABRIDGED` (`-50`)
  - Bonus narrateur préféré et préférence d'édition
  - Proximité de l'année de publication (`+20` / `+10` / `+5` / `-5`)
  - Popularité logarithmique bornée : `log10(grabs)` (plafond `100`), `log10(seeders)` (plafond `25`, `0 seeder` → `-10`)
  - Bonus de taille / densité : normalisé par la durée (**MiB/minute**) pour les audiobooks afin de récompenser un bon bitrate sans sur-favoriser les fichiers démesurés
  - Pénalité sur numéros de volumes ultérieurs non demandés
  - Correspondance exacte d'identifiant : **ISBN (`+200`)**, **ASIN (`+250`)**
  - Priorité de l'indexeur
- **Recherche Interactive & Audit Trail** (`internal/api/search.go`, `search_results.go`, `search_runs.go`, `internal/searchruns/store.go`) :
  - Renvoie les résultats acceptés (`results`) **ainsi qu'une section repliable `filtered`** (jusqu'à 100 releases rejetées avec leurs motifs explicites, **toujours téléchargeables manuellement** par l'utilisateur !).
  - Piste d'audit complète via `GET /api/v1/search/last-debug` et suivi en mémoire des exécutions de recherche asynchrone (`/api/v1/search/runs/{id}`, max 500 exécutions, TTL 1h).

### 5.4 Clients de Téléchargement (7 Intégrations) & Diagnostic Réseau/Chemins
Implémentés sous `internal/downloader/` (`adapter.go` et sous-packages dédiés) :
1. **SABnzbd** (Usenet, API REST)
2. **NZBGet** (Usenet, JSON-RPC, lecture des logs `loadlog` et diagnostic `sysinfo` pour détecter un UnRAR manquant)
3. **qBittorrent** (BitTorrent, Web API, authentification Basic optionnelle pour reverse proxy, ajout avec tag unique par grab, gestion des seed limits par indexeur)
4. **Transmission** (BitTorrent, RPC, suivi par **info-hash** afin d'éviter la suppression erronée liée aux IDs de session recyclés)
5. **Deluge** (BitTorrent, Web JSON-RPC, support du plugin Label avec mise en minuscules automatique)
6. **rTorrent / ruTorrent** (BitTorrent, XML-RPC via HTTP ou **SCGI direct** `internal/downloader/rtorrent/scgi.go`)
7. **slskd (Soulseek)** (`internal/downloader/slskd/`, `internal/soulseek/`) :
   - Sidecar opt-in exigeant **`slskd >= 0.26.0`** (`MinVersion`).
   - **Recherche interactive et grab manuel uniquement** (jamais sollicité par l'auto-grab).
   - Garde-fous stricts : plafonds recherche (`maxFiles = 5000`), limites de transfert (200 fichiers / 10 GiB), timeouts file d'attente (30m) et blocage (10m), content-check forcé en mode `block` (sauf `off`).
- **Capacités transverses des clients** : SSL, `urlBase`, séparation `enabledForBooks` / `enabledForAudiobooks`, catégories distinctes `category` et `categoryAudiobook`, `removeOnImport`, remapping de chemins `pathRemap` (`internal/pathmap/`).
- **Docteur de Chemins ("Diagnose")** (`internal/api/download_client_diagnose.go`, `download_client_diagnose_slskd.go`, `web/src/pages/settings/ClientDiagnosePanel.tsx`, `RemapAssistant.tsx`) : exécute **8 vérifications ordonnées** (connectivité, auth, accès au dossier de téléchargement, visibilité des fichiers, sonde de hardlink inter-systèmes de fichiers, permissions, etc.) + assistant interactif de configuration du `pathRemap`.

### 5.5 File Active, Pannes, Stalls, Retry & Blocklist
- **Surveillance de file** (`check-downloads` toutes les **15s**, `internal/scheduler/`, `internal/importer/scanner.go`) : suit l'avancement, déclenche l'import dès passage à `completed`, gère la sortie de `importHeld` (pair gating).
- **Détection & classification des échecs** (`internal/releasefail/`) :
  - Usenet : distingue les échecs de contenu (articles manquants, mot de passe, corruption) des pannes d'infrastructure (ex. inspection NZBGet `loadlog` + `sysinfo` pour détecter l'absence d'UnRAR + coupe-circuit par client `contentFailureBreaker`).
  - Torrent : détecte les trackers 404/410/5xx et les torrents jamais vus.
- **Détection des téléchargements bloqués (`check-stalled`)** (toutes les **5 minutes**, seuil par défaut **120 minutes**) :
  - Distingue un stall rapporté par le client (→ ajoute en **blocklist** et relance une recherche) d'un lien magnet sans métadonnées résolues (→ relance **sans** blocklister, avec **garde anti-panne globale** qui s'abstient si >50 % des torrents incomplets manquent simultanément de métadonnées).
  - Cooldown de re-grab sur torrent mort : `DeadRegrabCooldown = 6h`.
- **Rejet en un clic depuis l'historique** (`POST /api/v1/history/{id}/reject-import`, `internal/api/history_reject.go`) : détache et supprime le fichier importé, ajoute la release en blocklist, et repasse le livre en `wanted` pour relancer une acquisition propre.

### 5.6 Requêtes Utilisateurs & Workflow d'Approbation
Implémenté dans `internal/api/requests*.go` et `web/src/pages/requests/` :
- Les comptes `requester` peuvent demander un livre ou un auteur (avec choix du `mediaType` ebook/audiobook/both et de la **langue souhaitée**, migration `145_request_language.sql`).
- Plafond de requêtes en attente par utilisateur (`requests.max_pending_per_user`, défaut **25**).
- **Auto-approbation configurable** : réglage global `requests.auto_approve_default` + surcharge tri-state par utilisateur + plafond quotidien UTC par utilisateur (`auto_approve_daily_limit`).
- **Délégation `forUser`** permettant à des portails externes (type Seerr / AudioBookRequest) de soumettre des requêtes au nom d'un utilisateur via API Key.
- Approbation atomique (évite les doubles approbations concurrentes) et gestion de l'**élargissement de format** sur un livre déjà présent en bibliothèque (ex. livre déjà présent en ebook, requête d'ajout de l'audiobook → passage en `both`, `internal/api/requests_existing_book.go`).
- Notification webhook `requestCreated` déclenchée à la création.

---

## 6. Métadonnées & Enrichissement Externe

Bindery intègre un **agrégateur multi-providers reconfigurable à chaud sans redémarrage** (`internal/metadata/aggregator.go`, `aggregator_live.go`, `aggregator_providers.go`) reposant sur un cœur immuable échangé atomiquement (*atomic pointer swap*) afin que les requêtes en cours finissent sur le jeu de providers avec lequel elles ont démarré.

### 6.1 Inventaire des 10 Providers de Métadonnées
| # | Provider | Rôle | Protocole / API | Auth / Quota / Particularités (Fichiers sources) |
|---|---|---|---|---|
| 1 | **OpenLibrary** | Primaire (défaut) ou Enrichisseur | REST JSON (`https://openlibrary.org`, couvertures `https://covers.openlibrary.org`) | Gratuit sans clé ; nettoyage texte (`textclean.go`), marqueurs de format (`formatmarker.go`), résolution d'auteur canonique (`ResolveCanonicalAuthor`). (`internal/metadata/openlibrary/`) |
| 2 | **Hardcover** | Primaire ou Enrichisseur | GraphQL (`https://api.hardcover.app/v1/graphql`) | Token API obligatoire ; throttling partagé adaptatif (`throttle.go`), gestion de **quota journalier** + **mise en pause persistante sur token rejeté** (`daily_quota.go`), séries enrichies (`SeriesCatalogProvider`), listes d'import (`lists.go`), batch d'éditions (`EditionsBatchProvider`). (`internal/metadata/hardcover/`) |
| 3 | **Google Books** | Enrichisseur | REST JSON (`https://www.googleapis.com/books/v1`) | Clé API obligatoire ; distinction fine entre throttle minute et **épuisement du quota journalier** (`quotaExhaustedError`). (`internal/metadata/googlebooks/`) |
| 4 | **DNB** (Deutsche Nationalbibliothek) | Primaire ou Enrichisseur | SRU / MARC21 (`d-nb.info`) | Spécialisé catalogue germanophone ; gestion des identifiants d'autorité GND (`DE-588`), préservation des tomes (`Band 1` / `Band 2`), `CoverProvider` externe via le service **MVB** (`portal.dnb.de/opac/mvb/cover`). (`internal/metadata/dnb/`) |
| 5 | **Nasjonalbiblioteket (`nb`)** | Primaire uniquement (opt-in) | API NB.no / autorité Sikt NORAF | Catalogue norvégien, extraction séries (`series.go`) et œuvres (`works.go`). (`internal/metadata/nb/`) |
| 6 | **BnF** (Bibliothèque nationale de France) | Primaire uniquement (opt-in) | SRU / CQL (`bnf.fr`, `cql.go`, `records.go`) | Catalogue francophone, **pacer strict 1 req/s** (`pacer.go`), deadline de liaison (`link_deadline.go`), attribution Licence Ouverte 2.0 (`docs/third-party-data.md`). (`internal/metadata/bnf/`) |
| 7 | **Audnex** | Enrichisseur Audiobook (ASIN) | REST JSON (`api.audnex.us`, 10 régions Audible) | Enrichit narrateur, durée, ASIN, résumé et couverture audiobook ; interrupteur dédié `audnexOff`. (`internal/metadata/audnex/client.go`) |
| 8 | **Audible** | Catalogue Audiobook non officiel | API catalogue Audible | Utilisé pour la recherche/découverte d'ASIN audiobooks ; désactivable indépendamment (`audibleOff`). (`internal/metadata/audible/client.go`) |
| 9 | **Wikidata / Wikipedia / Wikimedia Commons** | Enrichisseur Auteur (opt-in) | `wikidata.org/w/api.php`, `commons.wikimedia.org/w/api.php`, `%s.wikipedia.org/api/rest_v1` | **Jamais par nom** : interroge uniquement via un identifiant d'autorité stocké (`authorityID`) ; file sérialisée 1 requête à la fois (`lookupSlot`), cache 30 jours (6h si partiel), backoff 15m sur 429/503 et 5m après 3 échecs, vignettes 400px avec attribution **CC BY-SA 4.0**. (`internal/metadata/wikidata/client.go`) |
| 10 | **RanobeDB** | Enrichisseur Light Novels (opt-in) | REST JSON (`https://ranobedb.org/api/v0`) | Enrichit uniquement le **titre officiel anglais** des light novels si vainqueur strict sur `sim_score` + correspondance exacte des numéros de volume + correspondance d'auteur ; pacer global **1 req/s** (<=60 req/min), redirection même-hôte uniquement, licence ODbL. (`internal/metadata/ranobedb/client.go`) |

### 6.2 Matching, Déduplication, Cache, Verrous & Proxy d'Images
- **Fan-out parallèle avec rapport de dégradation (`SearchOutcome`)** (`internal/metadata/aggregator.go`) : distingue explicitement *"le provider primaire n'a pas cet auteur"* de *"le provider primaire a expiré ou n'est pas configuré (`ErrProviderNotConfigured`)"* via `SearchOutcome.SafeToBind`, évitant d'attacher définitivement un auteur à un mauvais enrichisseur lors d'une panne passagère du primaire.
- **Déduplication & Ranking cross-providers** :
  - Auteurs : inversion automatique `"Nom, Prénom"` ↔ `"Prénom Nom"` + normalisation Unicode NFC/NFD (`textutil.NormalizeAuthorName`), suppression des noms dupliqués bruités (ex. `"Black, Chuck, Black, Chuck"` d'OpenLibrary), priorité stricte au provider primaire puis au plus riche en nombre d'œuvres/notes, rétrogradation des auteurs composites (`demoteCompositeAuthors`).
  - Livres : déduplication par ISBN normalisé puis par clé `(titre, auteur)`, re-ranking par pertinence tenant compte de la séparation titre/auteur dans la requête (évite que les *"Summary of..."* battent le vrai livre).
- **Caches singleflight** (`internal/metadata/cache.go`) : cache de recherche **5 minutes (1 000 entrées)** + cache d'éditions **24 heures (10 000 entrées)**, clés partitionnées par jeu de providers actif.
- **Verrouillage granulaire des champs (`locked_fields`)** (`internal/api/metadata_fields.go`, `docs/Metadata-Editing-Wiki.md`) : l'utilisateur peut éditer manuellement n'importe quel champ sur un livre ou une édition et le verrouiller pour que `refresh-metadata` ne l'écrase plus.
- **Proxy d'images serveur & Magasin permanent de couvertures** (`internal/api/imageproxy.go`, `internal/covers/`) :
  - Les couvertures distantes transitent par `/api/v1/images` (et `/opds/images`) protégé par `httpsec.PolicyStrict` (anti-SSRF), avec cache disque **TTL 30 jours** plafonné à **2 048 MiB**.
  - Les couvertures importées (upload manuel, Calibre `cover.jpg`, couverture extraite de fichier EPUB/Kindle) sont stockées localement de façon permanente dans `<dataDir>/covers/`.
- **Reliaison d'auteur (Relink & Bulk Relink)** (`internal/api/authors_relink.go`, `authors_bulk_relink.go`, `author_relink_candidates.go`) : permet de migrer un ou plusieurs auteurs d'un provider à un autre (ex. OpenLibrary → Hardcover ou DNB) ou de réconcilier des auteurs importés localement (`calibre:`, `abs:`, `manual:`).

---

## 7. Bibliothèques, Organisation, Collections & Étagères

- **Dossiers Racines (`Root Folders`)** (`internal/api/root_folders.go`, `web/src/pages/settings/RootFoldersTab.tsx`) :
  - Support de multiples `root_folders` typés par média (`ebook`, `audiobook`, `both`), avec dossier par défaut sélectionnable.
  - Chaque auteur est rattaché à un `root_folder_id`. Surveillance automatique de l'existence, de la lisibilité et de l'espace disque libre dans `GET /api/v1/system/health` (warning sous `<10 GiB ET <5%`, erreur sous `<2 GiB ET <1%`).
- **Séries comme entité de premier ordre** (`internal/api/series*.go`, `web/src/pages/SeriesPage.tsx`, `docs/Hardcover-Series-Wiki.md`) :
  - Gestion complète : création manuelle ou depuis Hardcover (`series_create_hardcover.go`), fusion de séries dupliquées (`series_merge.go`, `series_duplicates.go`), liaison Hardcover (`series_hardcover_link.go`), diff entre la série locale et le catalogue Hardcover (`series_hardcover_diff.go`), comblement des tomes manquants en un clic (`series_fill.go`), monitoring automatisé (`series_monitor.go`), exclusions livre/série (`book_series_exclusions.go`).
- **Wanted / Manquants (`WantedPage.tsx`)** : vue dédiée aux livres suivis non encore acquis (avec distinction ebook vs audiobook manquant), recherche individuelle ou par lot.
- **Détection & Résolution des Doublons (`DuplicatesPage.tsx`, `internal/duplicates/`, `internal/api/library_duplicates.go`)** :
  - Analyse par auteur regroupant les livres potentiellement dupliqués selon des règles typées (`RuleID` : titres normalisés, éditions proches, slots de série identiques) avec conservation visible des membres exclus (`Excluded`) pour permettre un `Undo` immédiat.
- **Collections / Étagères libres / Tags** :
  - **Non supportés en tant que collections/étagères personnalisées libres** : les anciennes tables `tags` et `author_tags` ont été explicitement **supprimées** dans la migration `049_drop_tags.sql`. L'organisation repose sur les **Auteurs**, les **Séries**, les **Genres**, les **Root Folders**, les **Listes d'import Hardcover** (pour la veille/wishlist externe), les **Requêtes**, et le statut **`excluded`** / **`monitored`**.
- **Isolation multi-utilisateurs (Tenancy opt-in)** : avec `BINDERY_ENFORCE_TENANCY=true`, chaque utilisateur (`user` / `admin`) dispose de sa propre vue cloisonnée d'auteurs, livres, séries et dossiers racines (les `requester` voient une projection lecture-seule filtrée de la bibliothèque partagée sans exposition de chemins disques via `/api/v1/requests/library`).

---

## 8. Navigation, Découverte, Recherche & Filtrage

### 8.1 Navigation & Pages Principales (`web/src/App.tsx`, `web/src/components/navGroups.ts`)
L'interface regroupe les pages en entrées principales et onglets contextuels :
- **Dashboard** (`/dashboard`, `DashboardPage.tsx`) : statistiques de collection, récapitulatif annuel (*Year-in-Review*), arrivages récents, séries presque complètes, état de santé système.
- **Library** (groupe d'onglets) :
  - **Authors** (`/`, `AuthorsPage.tsx`) : vue grille/liste, tri (`authorSortModes.ts`), actions en masse (*bulk edit/monitor/delete/relink*), bannière `SetupChecklist` au premier démarrage.
  - **Books** (`/books`, `BooksPage.tsx`) : catalogue global filtrable (statut, format, langue, genre, suivi, fichier présent/manquant), actions par lot.
  - **Series** (`/series`, `SeriesPage.tsx`) : toutes les séries avec progression de complétion, liaison Hardcover et comblement.
  - Pages de détail : `AuthorDetailPage.tsx` (`/authors/:id`), `BookDetailPage.tsx` (`/books/:id` avec recherche interactive intégrée, gestion des fichiers, éditions, séries, historique, édition/verrouillage de métadonnées), `DuplicatesPage.tsx` (`/duplicates`).
- **Activity** (groupe d'onglets) :
  - **Wanted** (`/wanted`, `WantedPage.tsx`)
  - **Queue** (`/queue`, `QueuePage.tsx`) : file active en temps réel + releases en attente (`pending_releases`) + résolution d'erreurs d'import.
  - **History** (`/history`, `HistoryPage.tsx`) : journal des grabs, imports, upgrades, échecs, avec action "Rejeter l'import".
  - **Requests** (`/requests`, `RequestsPage.tsx`, visible aux admins avec badge de compteur) + **Blocklist** (`/blocklist`, `BlocklistPage.tsx`).
- **Import** (`/import`, `ImportPage.tsx`) : onglets *In your library* (adoption) et *From a folder* (import manuel/bulk).
- **Calendar** (`/calendar`, `CalendarPage.tsx`, `calendarBuckets.ts`) : calendrier des sorties passées et à venir des auteurs/séries suivis, groupées par tranches temporelles.
- **Discover** (`/discover`, `DiscoverPage.tsx`) : moteur de **recommandations personnalisées** (`internal/recommender/recommender.go`, `scorer.go`) calculé quotidiennement (`recommendations`, 24h) à partir des auteurs, séries et genres déjà présents en bibliothèque, avec ajout direct, rejet par livre (`recommendation_dismissals`) ou exclusion d'auteur (`recommendation_author_exclusions`).
- **Recherche globale & Ajout** (`/search`, `SearchPage.tsx`, `internal/api/library_search.go`) : recherche unifiée bibliothèque locale (avec pliage Unicode/diacritiques `textutil.FoldForSearch`) + recherche live multi-providers (auteurs, livres, ISBN, séries Hardcover).
- **Shell dédié `requester`** (`navGroups.ts`) : navigation réduite strictement à 3 pages plates : *Library* (projection lecture-seule `/`), *Request* (`/request`), *My Requests* (`/my-requests`).
- **Personnalisation de la barre de navigation** (`web/src/components/navVisibility.ts`) : chaque navigateur peut masquer librement `dashboard`, `import`, `calendar` et `discover` (stocké dans `localStorage` sous `bindery.nav.hidden`, synchronisé entre onglets via événement `storage`).
- **Persistance d'état dans l'URL** (`listStateInUrl.test.tsx`) : filtres, tris et pages sont conservés dans les paramètres de requête URL.

---

## 9. Lecteur Ebook / PDF / Comics Intégré

**Non supporté.**

- Bindery **n'inclut aucun lecteur intégré** pour EPUB, PDF, MOBI, AZW3, CBZ/CBR ou DJVU (`README.md`, `docs/ROADMAP.md`, `web/src/App.tsx`). Cette absence est un choix d'architecture assumé (*« Bindery acquires and organizes books; it is not a reader »*).
- **Capacités adjacentes existantes dans le code** (`internal/api/files.go`, `internal/opds/builder.go`) :
  - Téléchargement authentifié direct des fichiers ebook via `GET /api/v1/book/{id}/file` (et `GET /api/v1/book/{id}/files/{fileId}`) avec gestion complète des en-têtes HTTP **`Range`** (`http.ServeContent`) et sélection automatique du format préféré (`EPUB > KEPUB > AZW3 > MOBI > PDF`).
  - Distribution vers des liseuses/applications de lecture via **OPDS 1.2** (`/opds/`).
  - Livraison automatique vers des serveurs de lecture dédiés : **Calibre / Calibre-Web-Automated**, **Grimmory** (BookDrop), **BookOrbit**, **Kavita / Komga / Storyteller** (via dossiers racines partagés ou Drop Folders).

---

## 10. Lecteur Audio & Streaming

**Non supporté.**

- Bindery **n'inclut aucun lecteur audio intégré**, aucun transcodeur audio (pas d'`ffmpeg`), ni streaming HLS/DASH, ni gestion de chapitres/vitesse de lecture/minuterie de sommeil (`README.md`, `docs/ROADMAP.md`, `web/src/App.tsx`).
- **Capacités adjacentes existantes dans le code** (`internal/api/files.go`) :
  - **Téléchargement de fichier audio unique** (`GET /api/v1/book/{id}/file?format=audiobook`) : servi via `http.ServeContent` avec support natif HTTP **`Range`** (reprise de téléchargement / lecture directe possible depuis un client externe).
  - **Streaming ZIP à la volée pour les audiobooks multi-fichiers** (`internal/api/files.go`) : lorsqu'un audiobook est un répertoire de pistes (MP3/M4A/FLAC), Bindery génère un flux **`zip.Store` non compressé** à la volée (sans fichier temporaire disque et sans surcoût CPU sur des flux audio déjà compressés), avec **filtrage de confidentialité inter-livres** (n'inclut jamais les fichiers appartenant à d'autres livres partageant éventuellement le même dossier) et un **délai d'inactivité glissant de 5 minutes** (*rolling stall deadline*) pour libérer les connexions clientes figées.
  - **Handoff vers serveurs audio dédiés** : déclenchement automatique du scan **Audiobookshelf** après import (`internal/abs/`), et mode **Drop Folder avec Pair Gating** (`import.drop_pair_gating`) pour alimenter **Storyteller** avec des paires ebook+audiobook synchronisées.

---

## 11. Gestion Podcasts

**Non supporté.**

- Aucune fonctionnalité de gestion de podcasts (abonnements RSS de podcasts, épisodes, téléchargement d'épisodes ou lecteur) n'existe dans Bindery.
- **Preuves explicites dans le code et la documentation** :
  - Les périodiques et podcasts sont explicitement déclarés hors périmètre (`README.md`, `docs/ROADMAP.md`).
  - L'importateur Audiobookshelf (`internal/abs/`) **rejette explicitement** les bibliothèques ABS de type podcast lors de la découverte et de l'import, n'acceptant que les bibliothèques de type livres (`book`).

---

## 12. Suivi de Lecture/Écoute, Statistiques & Social/Journal

### 12.1 Suivi de Lecture / Écoute & Social
- **Non supporté** : aucun suivi de progression de lecture/écoute (pages, pourcentage, positions audio, signets, surlignages, notes de lecture), aucun journal de lecture, aucune critique/notation utilisateur, aucun profil social ni partage communautaire. (Les colonnes `average_rating` / `ratings_count` proviennent exclusivement des providers de métadonnées pour le tri et le filtrage).

### 12.2 Statistiques de Collection & Récapitulatif Annuel (*Year-in-Review*)
Implémenté côté backend dans `internal/api/stats.go` (`GET /api/v1/stats/collection?year=YYYY`) et côté frontend dans `web/src/pages/DashboardPage.tsx` :
- **Vue globale de la collection** :
  - Compteurs totaux : auteurs, livres acquis, livres voulus (`wanted`), taille disque agrégée (alimentée par le job `book-file-sizes`).
  - Répartition par format (`ebook` seul, `audiobook` seul, `both` double-format).
  - **Graphique de croissance sur 24 mois** (acquisitions mensuelles).
  - **Séries complètes** et **séries presque complètes** (pour repérer en un coup d'œil les derniers tomes manquants).
  - **Top auteurs** (par nombre de titres acquis) et **arrivages récents**.
- **Récapitulatif annuel (*Year-in-Review Recap*)** (`?year=YYYY`) :
  - Nombre de livres acquis sur l'année civile demandée, ventilation `byFormat`, courbe `byMonth`, `topAuthors` de l'année, `seriesCompleted` au cours de l'année.
  - Renvoie jusqu'à **24 URLs de couvertures proxifiées sur la même origine** (`/api/v1/images`) afin de permettre le **rendu canvas client-side sans erreur CORS/tainted-canvas** dans le dashboard.

---

## 13. Synchronisation Liseuses, Protocoles & Écosystème Externe

Bindery est conçu comme un **nœud d'orchestration central** doté d'intégrations bidirectionnelles riches avec l'écosystème auto-hébergé.

### 13.1 Catalogue OPDS 1.2 & OpenSearch 1.1 (`internal/opds/builder.go`, `internal/api/opds*.go`)
- Monté sous `/opds/` :
  - Flux racine (`/opds/`), par auteurs (`/opds/authors`, `/opds/authors/{id}`), par séries (`/opds/series`, `/opds/series/{id}`), ajouts récents (`/opds/recent`), recherche plein texte (`/opds/search?q=...`) accompagnée de son descripteur **OpenSearch 1.1** (`/opds/opensearch.xml`), fiche livre, liens d'acquisition directs et couvertures proxifiées (`/opds/images`).
- **Authentification** : HTTP Basic (`opds_basic.go`), API Key ou cookie de session.
- **Sécurité & Isolation** : respecte `BINDERY_ENFORCE_TENANCY` ; **interdit (`403 Forbidden`) aux comptes `requester`** afin qu'ils ne puissent pas contourner le cloisonnement de téléchargement.
- **Non supporté** : pas de protocole **Kobo Sync** natif, pas de serveur **KOReader Progress Sync**, pas de **Send-to-Kindle** (SMTP) ni d'export Kindle direct (délégués à Calibre/CWA/Grimmory/BookOrbit).

### 13.2 Écosystème Calibre (3 Modes + File Persistante) (`internal/calibre/`, `internal/api/calibre*.go`, `docs/Calibre-Integration-Wiki.md`)
1. **CLI `calibredb`** (`internal/calibre/client.go`) : invoque `calibredb` en local ou vers un Content Server distant, en **nettoyant toutes les variables d'environnement `BINDERY_*`** avant exécution pour éviter toute fuite de secrets vers le sous-processus.
2. **Plugin Bindery Bridge — Mode Push & Mode Pull** (`internal/calibre/plugin_client.go`, `delivery_pull.go`, `delivery_worker.go`, `internal/api/calibre_bridge.go`) :
   - **Négociation de capacités** avec le plugin Calibre : `book_metadata`, `cover`, `path_probe`, `metadata_update`, `error_codes`, `add_format`.
   - **Mode Push** : Bindery pousse fichiers, métadonnées et couvertures vers le plugin HTTP.
   - **Mode Pull** (`/bridge/v1/*`) : conçu pour les topologies où Calibre tourne sur un poste de bureau derrière NAT (non joignable par le serveur Bindery). Authentification par **clé Bearer dédiée** + **rate limiter propre**. Le plugin vient tirer les livraisons en attente.
   - **File de livraison persistante (`calibre_deliveries`)** : traitée toutes les minutes (`calibre-deliver`), avec backoff exponentiel et **jusqu'à 8 tentatives**, suivi d'état et panneau dédié dans `CalibreDeliveryPanel.tsx` + action *Push All*.
3. **Miroir d'ingestion CWA / Drop Folder** : dépôt dans le dossier d'ingestion de Calibre-Web-Automated ou d'un outil externe (`external` mode).
4. **Synchronisation descendante (Calibre → Bindery)** : lecture read-only de `metadata.db` au démarrage et toutes les 24h (`calibre-sync`) avec provenance et rollback complet.

### 13.3 Autres Intégrations Écosystème
- **Audiobookshelf (ABS)** (`internal/abs/`, `internal/api/abs*.go`) : import multi-bibliothèques + déclenchement automatique de scan ABS post-import (`abs.NewScanNotifier`).
- **Grimmory** (`internal/grimmory/client.go`, `internal/api/grimmory*.go`) : authentification par **JWT (login + refresh auto)** ou **API Key**, envoi multipart vers **BookDrop** post-import et synchronisation en masse (*bulk push*) avec traçabilité dans `grimmory_pushes`.
- **BookOrbit** (`internal/bookorbit/`, `internal/api/bookorbit.go`) : import via clé API read-only `bok_` + lien direct *"Open in BookOrbit"* pour les admins.
- **Prowlarr** (`internal/prowlarr/syncer.go`, `internal/api/prowlarr.go`) : synchronisation d'indexeurs au démarrage et à la demande/périodique.
- **Compatibilité *arr & API Companion** :
  - `GET /api/queue` (`internal/api/queue_arr.go`) : endpoint de file d'attente au format compatible *arr (pour widgets/outils tiers tels que Harpoon, Homepage, Homarr).
  - **`GET /api/v1/library/export`** (`internal/api/library_export.go`) : contrat d'export v1 paginé par *keyset* (curseur) conçu spécifiquement pour les applications compagnons et synchronisations incrémentales externes.
  - **API REST complète v1** (`/api/v1/*`, documentée exhaustivement dans `docs/API.md` — 2 753 lignes) + **Webhooks** sortants (section 15).

---

## 14. Utilisateurs, Authentification, Permissions & Sécurité

L'architecture de sécurité de Bindery est particulièrement mature et défensive (`internal/auth/`, `internal/httpsec/`, `internal/api/auth*.go`, `docs/multi-user.md`, `docs/auth-oidc.md`, `docs/auth-proxy.md`).

### 14.1 Modes d'Authentification (4 Modes via `BINDERY_AUTH_MODE`)
1. **`enabled`** (défaut) : authentification obligatoire par compte local (onboarding forcé vers `/setup` au premier démarrage), OIDC, ou clé API (`X-Api-Key`).
2. **`local-only`** (`internal/auth/localonly.go`, `localip.go`) : autorise les requêtes sans login depuis loopback / RFC1918 uniquement, **protégé par `BINDERY_ALLOWED_HOSTS`** (anti-DNS-rebinding `internal/auth/hostcheck.go`), tout en conservant le rôle exact d'un cookie de session s'il est présent (un `requester` connecté n'est jamais élevé en `admin`).
3. **`proxy`** (`docs/auth-proxy.md`) : authentification déléguée par en-tête de reverse proxy (Authelia, Authentik, Traefik ForwardAuth, etc.) avec **refus ferme au démarrage si `BINDERY_TRUSTED_PROXY` n'est pas configuré** (*fail-closed gate*).
4. **`disabled`** : accès ouvert (également protégé contre le DNS-rebinding via `BINDERY_ALLOWED_HOSTS`).

### 14.2 Mots de Passe, Sessions & Clés API
- **Mots de passe (`internal/auth/password.go`)** :
  - **Argon2id** au format PHC (`m=65536` / 64 MiB, `t=1`, `p=4`, sel 16 octets, clé 32 octets, conforme OWASP 2024).
  - **Sémaphore global `kdfSlots`** (`clamp(GOMAXPROCS, 2, 4)`, plafond mémoire pic à 256 MiB) pour empêcher tout OOM-kill par rafale de tentatives de login distribuées.
  - **Garde de bornes à la vérification** (`argonMaxMemory=256 MiB`, `argonMaxTime=10`, `argonMaxThreads=8`) contre des hashes altérés.
  - **Égalisation de temps (`DummyPasswordHash` / `HashOrDummy`)** : exécute toujours un Argon2id complet même si l'utilisateur n'existe pas ou est provisionné par SSO/OIDC sans mot de passe, rendant impossible l'énumération d'utilisateurs par timing.
- **Sessions Cookies (`internal/auth/session.go`)** :
  - Cookies **auto-contenus signés HMAC-SHA256** (`bindery_session`), format courant **`v4.<key_id>.<user_id>.<session_epoch>.<expires_unix>.<session_id>.<hmac>`** (16 octets aléatoires de `session_id` par connexion, décodage base64url strict).
  - Durée : **12 heures** par défaut (`SessionDurationShort`), **30 jours** si *"Remember me"* (`SessionDuration`).
  - **Révocation immédiate par session** : la déconnexion stocke le hash SHA-256 du payload signé (`SessionTokenHash`) dans `session_revocations` jusqu'à expiration naturelle.
  - **Révocation globale par utilisateur** : tout changement ou reset de mot de passe incrémente `users.session_epoch`, invalidant instantanément tous les cookies de cet utilisateur.
  - **Rotation douce du secret de signature** : vérifie `{session_secret, session_secret_previous}` (avec routage rapide par `key_id` 8 hex chars) sans déconnecter les utilisateurs actifs.
- **Clés API** : transmise via en-tête `X-Api-Key` (le paramètre de requête `?apikey=` est **explicitement bloqué sur toutes les routes de mutation**).

### 14.3 OpenID Connect (OIDC / SSO) (`internal/api/auth_oidc.go`, `oidc_redirect.go`, `docs/auth-oidc.md`)
- Flux **Authorization Code + PKCE** complet (`coreos/go-oidc/v3`).
- Cookie de flux dédié **`__Host-bindery_oidc_flow`** sur HTTPS.
- Secrets injectables par variables d'environnement **`BINDERY_OIDC_<ID>_CLIENT_SECRET`** liés à **`BINDERY_OIDC_<ID>_ISSUER`** (ne jamais exposer les secrets en base si souhaité).
- **Auto-récupération en arrière-plan** si le fournisseur OIDC est injoignable au démarrage (retries de discovery).
- Filtrage par liste blanche de groupes, attribution autoritaire du rôle admin via **`BINDERY_OIDC_ADMIN_GROUP`**, liaison automatique par e-mail vérifié (`email_verified`), mode **SSO-only** (désactivation du formulaire local) avec promotion *one-shot* du premier administrateur.

### 14.4 Rôles, Permissions, Rate Limiting & Isolation
- **3 rôles** (`internal/auth/roles.go`) :
  - **`admin`** : contrôle complet de l'instance, paramètres, sauvegardes, logs, utilisateurs, approbations de requêtes.
  - **`user`** : gestion de bibliothèque, acquisitions, téléchargements, OPDS (cloisonné à ses propres données si `BINDERY_ENFORCE_TENANCY=true`).
  - **`requester`** (`internal/auth/requester.go`, `requester_limiter.go`) :
    - Soumis à une **allowlist stricte fermée par défaut (`RequesterAllowList`)** : toute nouvelle route ajoutée au routeur est refusée (`403`) par défaut ; refuse également `RawPath`, segments `.`/`..`, doubles slashes, `%`, `\`, caractères de contrôle et désaccord `RouteMethod`.
    - **Double token-bucket par utilisateur** (évite qu'un `requester` n'épuise le quota Hardcover ou ne sature le proxy d'images) :
      - `LimitProvider` (recherches & `POST /requests`) : burst **20**, recharge **1 toutes les 3s** (max 1 024 buckets, expiration 10 min d'inactivité).
      - `LimitImage` (`/api/v1/images`) : burst **240**, recharge **4/sec**.
- **Suppression d'utilisateur sécurisée** (`web/src/pages/DeleteUserDialog.tsx`, `internal/api/auth_users.go`) : prévisualisation des comptages (`409` avec volumes) et choix explicite entre stratégie **`reassign`** (réaffectation des entités à un autre utilisateur) ou **`purge`** (suppression).

### 14.5 Défenses Applicatives (CSRF, En-têtes, SSRF, Rédaction de Secrets)
- **CSRF** (`internal/auth/csrf.go`) : double-submit cookie + en-tête `X-CSRF-Token` + en-tête `X-Requested-With: bindery-ui` (exempté pour `X-Api-Key`).
- **En-têtes HTTP de sécurité** (`internal/api/securityheaders.go`) :
  - `Content-Security-Policy`: `default-src 'self'; img-src 'self' data: https:; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self'; frame-ancestors <'none' ou BINDERY_FRAME_ANCESTORS>; base-uri 'self'; form-action 'self'`
  - `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, `X-Frame-Options: DENY` (omis si `BINDERY_FRAME_ANCESTORS` est défini pour Organizr/dashboards).
  - `Strict-Transport-Security: max-age=63072000; includeSubDomains` (uniquement sur TLS ou `X-Forwarded-Proto: https`).
- **Protection SSRF à 4 niveaux** (`internal/httpsec/ssrf.go`) :
  - `PolicyStrict` (proxy d'images, webhooks externes) : bloque loopback, RFC1918, link-local, métadonnées cloud (`169.254.169.254`, `metadata.google.internal`), IPv6 ULA et plages réservées.
  - `PolicyLAN` : autorise RFC1918 pour services LAN (ntfy/homelab), bloque loopback/link-local/cloud-metadata.
  - `PolicyLANLoopback` : ajoute loopback pour services colocalisés (`network_mode: host`).
  - `PolicyService` : pour URLs saisies par l'admin (indexeurs, Prowlarr, clients, ABS, Grimmory, Calibre), autorise en plus le link-local **uniquement** si `BINDERY_ALLOW_LINK_LOCAL_SERVICES=true` (support Podman rootless avec `pasta` sur `169.254.1.2` !) tout en gardant les métadonnées cloud bloquées.
  - Résolution de **tous les enregistrements A/AAAA** + garde au moment du `DialContext` (anti-DNS-rebinding) + `RedirectGuard` qui **retire les en-têtes d'authentification sur changement d'origine**.
  - Proxy sortant configurable (`internal/httpsec/proxy.go`).
- **Rédaction cryptographique de secrets** (`internal/httpsec/redact*.go`, `internal/notifier/redact.go`, `internal/api/history_redact.go`) :
  - Masque systématiquement les identifiants dans les userinfo d'URL, paramètres query/fragment, tokens dans les chemins (webhooks Discord, Telegram `/bot...`, Apprise `/notify/<key>`, topics ntfy, clés passkey de trackers dans les liens magnet) via un marqueur HMAC déterministe (`REDACTED-xxxxxxxxxxxx`) qui préserve la distinction entre deux GUIDs tout en rendant toute fuite de secret impossible dans les logs, erreurs API et historique.
  - Les champs secrets en settings sont **write-only** (jamais renvoyés en clair par l'API GET).

---

## 15. Notifications, Tâches de Fond & Automatisation Système

### 15.1 Inventaire Exhaustif des 18 Tâches Planifiées (`internal/scheduler/`)
Toutes les tâches utilisent `robfig/cron/v3` avec le wrapper **`SkipIfStillRunning`** (garantit l'absence de chevauchement) et exposent leur état (`Interval`, `LastSuccess`) dans le système de santé et les métriques Prometheus :

| # | Nom du Job | Cadence par défaut | Rôle exact |
|---|---|---|---|
| 1 | `check-downloads` | **15 s** | Poll des clients actifs, suivi d'état, déclenchement des imports, libération `importHeld` (pair gating). |
| 2 | `check-stalled` | **5 min** | Détection des téléchargements figés (défaut 120m) et magnets sans métadonnées (garde panne >50%), blocklist & re-recherche. |
| 3 | `download-client-health` | **15 min** | Sonde périodique des clients de téléchargement actifs + émission webhook `health`. |
| 4 | `search-wanted` | **12 h** (configurable) | Recherche automatique des livres `wanted` (respecte `autoGrab.enabled`, `book_search_holds`, cooldowns, quotas indexeurs, ebook upgrades). |
| 5 | `refresh-metadata` | **1 h** (échelonné) | Rafraîchissement étalé des métadonnées auteurs/livres/éditions (respecte `locked_fields`). |
| 6 | `scan-library` | **6 h** (configurable) | Scan des `root_folders`, réconciliation disque/DB, création `unmatched_units`, extraction langues/couvertures manquantes. |
| 7 | `calibre-sync` | **24 h** (+ démarrage) | Synchronisation descendante read-only depuis `metadata.db` Calibre si configuré. |
| 8 | `recommendations` | **24 h** | Recalcul du moteur de recommandations personnalisées (`/discover`). |
| 9 | `hardcover-sync` | **24 h** (1h–168h) | Synchronisation des listes d'import Hardcover configurées (`import_lists`). |
| 10 | `telemetry-ping` | **24 h** (+ démarrage) | Envoi du ping anonyme quotidien + récupération de `latest_version` (uniquement sur builds release semver, si non opt-out). |
| 11 | `book-file-sizes` | **24 h** (+ démarrage) | Calcul/backfill asynchrone des tailles de fichiers dans `book_files` pour les statistiques. |
| 12 | `scheduled-backup` | **1 h** (+ démarrage) | Tick horaire exécutant les sauvegardes SQLite planifiées + rotation selon politique de rétention (`internal/backup/`). |
| 13 | `log-trim` | **24 h** | Purge des anciens logs dans la table SQLite `logs` selon la rétention configurée. |
| 14 | `download-trim` | **6 h** | Nettoyage des anciens enregistrements terminés de la table `downloads`. |
| 15 | `author-discovery` | **1 h** (tick, cadence 24h–720h) | Vérification des nouvelles sorties d'auteurs suivis + émission webhook `bookAnnounced`. |
| 16 | `series-monitoring` | **1 h** (tick, cadence 24h–720h) | Veille des séries suivies (`upcoming` / `all`), pose des `book_search_holds`, ajout automatique des nouveaux tomes. |
| 17 | `notification-deliver` | **1 min** | Dépilement de l'outbox persistante `notification_deliveries` avec retries et backoff. |
| 18 | `calibre-deliver` | **1 min** | Dépilement de la file `calibre_deliveries` (push plugin / `calibredb`, jusqu'à 8 essais). |

### 15.2 Système de Notifications & Webhooks (`internal/notifier/`)
- **Transport unifié HTTP Webhook intelligent** (`notifier.go`, `outbox.go`) :
  - Au lieu de maintenir une vingtaine de SDK propriétaires, Bindery propose un moteur webhook HTTP configurable (`URL`, `Method` défaut `POST`, `Headers` JSON personnalisés, `Topic` optionnel) avec **compatibilité native automatique** pour les relais populaires :
    - **ntfy** : si `topic` est renseigné, publie automatiquement en JSON vers la racine du serveur (`ntfyRootURL`) avec `"topic"` dans le corps afin que ntfy effectue un rendu natif (au lieu d'afficher du JSON brut).
    - **Apprise (`apprise-api`)** : détecte automatiquement les cibles `/notify`, `/notify/<key>`, `/notify/apprise`, injecte systématiquement `body` et `title`, et **supprime la clé top-level `format`** (réservée par Apprise pour `text`/`html`/`markdown` et qui causait des HTTP 400) tout en conservant le miroir `mediaFormat` sur tous les payloads !
    - **Home Assistant, Discord (via proxy/headers), Slack, Telegram, Gotify, Pushover** : utilisables directement ou via Apprise/ntfy grâce au schéma de payload normalisé façon Sonarr/Radarr (`eventType`, `title`, `message`, `body`, `item`, `author`, `format`, `mediaFormat`, etc.).
- **7 Événements déclencheurs (+ `test`)** (`internal/notifier/notifier.go`) :
  1. `grabbed` (*Release Grabbed*)
  2. `bookImported` (*Book Imported*)
  3. `upgrade` (*Book Upgraded* — **bien émis** lors d'un upgrade ebook réussi dans `internal/importer/scanner_import.go:1406`, malgré un commentaire obsolète dans `NotificationsTab.tsx:16`)
  4. `downloadFailed` (*Download Failed*)
  5. `health` (*Download Client Unhealthy* et *Indexer Unhealthy*)
  6. `bookAnnounced` (*New Book(s) Found* — découverte de nouvelles sorties)
  7. `requestCreated` (*Book/Author Requested*)
- **Fiabilité & Sécurité** :
  - **Outbox persistante SQLite (`notification_deliveries`)** : garantit la livraison même en cas d'indisponibilité temporaire du destinataire, avec consultation du journal de livraison directement dans `Settings > Notifications` (`NotificationDeliveryLog.tsx`).
  - **Revalidation SSRF au moment de l'envoi** (anti-DNS-rebinding).
  - **Assainissement anti-mention & anti-markdown** (`internal/notifier/sanitize.go`) : neutralise `@everyone`, `@here`, `<!channel>`, `<!here>`, `<@U...>`, `<@&role>`, et liens forgés Slack `<url|text>` dans les textes provenant de providers tiers non fiables.

---

## 16. Administration, Configuration, Sauvegardes & Observabilité

### 16.1 Panneau de Paramètres & Registre Centralisé
- **Registre unique de paramètres** (`internal/api/settings_registry.go`, 776 lignes) : chaque clé est décrite avec valeur par défaut, validateur, redaction secret et effets de bord live.
- **Interface Settings riche avec recherche instantanée** (`web/src/pages/SettingsPage.tsx`, `SettingsSearch.tsx`, `settingsSearchIndex.ts`, `settingsFieldIndex.ts`) :
  - Auto-save avec retour visuel (`useAutoSave.ts`, `useCommitField.ts`), regroupé en onglets dédiés : `General`, `Root Folders`, `Storage`, `Naming`, `Quality`, `Metadata`, `Indexers`, `Download Clients`, `Import`, `Calibre`, `Audiobookshelf`, `BookOrbit`, `Grimmory`, `Notifications`, `Blocklist`, `Schedules`, `API Keys`, `Logs & Backups`, `Advanced`, `About`, plus gestion dédiée `/users` (`UsersPage.tsx`).
  - **Vérification d'intégrité DB depuis l'UI** (`DatabaseCheckSection.tsx`, `internal/api/dbintegrity.go`) : permet d'inspecter et réparer les clés étrangères orphelines sans accès shell.

### 16.2 Sauvegardes & Restauration (`internal/backup/backup.go`, `internal/api/backup.go`)
- **Sauvegardes WAL-cohérentes à chaud** via `VACUUM INTO` exécuté sur une **connexion SQLite `mode=ro` dédiée** (ne bloque jamais l'application), écriture atomique `.tmp` → `chmod 0600` → `rename`, libellé personnalisé optionnel sanitisé (`bindery_YYYYMMDD_HHMMSS_<label>.db`, max 40 chars).
- **Sauvegardes planifiées + rotation automatique** (`scheduled-backup`).
- **Restauration à froid sécurisée** : exige l'en-tête `X-Confirm-Restore: true`, vérifie l'intégrité SQLite (`integrity_check` + `quick_check`) **avant** staging, copie atomiquement vers `<dbPath>.restore-pending` (`0600`), puis `db.ApplyPendingRestore` procède à l'échange propre au démarrage suivant (en re-vérifiant le fichier et sans risque de rejeu d'anciens frames WAL sur la base restaurée !).

### 16.3 Observabilité : Logs UI, Santé Système, Prometheus & Télémétrie
- **Double pipeline de logs** (`internal/logbuf/ring.go`, `internal/api/logs.go`, `LogsTab.tsx`) :
  - `logbuf.Tee` duplique chaque enregistrement `slog` vers `stdout` (JSON) + un **ring buffer en mémoire de 1 000 entrées** + la table SQLite **`logs`** (interrogeable par niveau, fenêtre `from`/`to`, pagination, téléchargement de bundle).
  - **Bascule dynamique du niveau `DEBUG` / `INFO` à chaud** depuis l'interface web sans redémarrage (`Ring.SetLevel`).
- **Sondes & Tableau de Santé Système** (`internal/api/system_health.go`, `system_health_backup.go`, `cmd/bindery/main.go`) :
  - `GET /api/v1/health` (liveness) & `GET /api/v1/health/ready` (readiness).
  - `GET /api/v1/system/health` (admin) : agrège 6 sources avec budgets de timeout indépendants (`2s` DB, `2s` stat par dossier racine avec **déduplication *in-flight* contre les montages NFS/SMB gelés** afin qu'un NAS suspendu n'empile jamais de goroutines) :
    1. Indexeurs (erreurs <24h, refus 1xx permanents, cooldowns)
    2. Clients de téléchargement
    3. File d'attente (échecs / bloqués)
    4. Dossiers racines (existence, ouverture+lecture effective, espace disque : warning `<10 GiB ET <5%`, erreur `<2 GiB ET <1%`)
    5. Scheduler (détection de job périmé > `max(3 × interval, 15m)`, uniquement après une durée d'uptime suffisante pour éviter les faux positifs au redémarrage)
    6. Sauvegardes planifiées.
  - **Bannière de pipeline bloqué (`setup_blocked.go`, `SetupChecklist.tsx`)** : même après la fin de l'onboarding, alerte l'admin sur la page d'accueil si un problème persistant bloque les imports (stockage, aucun indexeur actif, clients en échec).
- **Métriques Prometheus** (`internal/metrics/`, `docs/metrics.md`, `charts/bindery/`) :
  - Exposé sur `/metrics` (activable/protégé), livré avec `ServiceMonitor`, `PrometheusRule` d'alertes prêtes à l'emploi et un **dashboard Grafana complet** (`charts/bindery/dashboards/bindery.json`).
- **Télémétrie Anonyme Transparente** (`internal/telemetry/client.go`, `PRIVACY.md`) :
  - Ping quotidien vers `https://api.getbindery.dev/api/ping` (désactivable avant le premier démarrage par `BINDERY_TELEMETRY_DISABLED=true` ou via setting `telemetry.enabled=false`).
  - **Ignoré automatiquement** sur les builds non-release (`dev`, `sha-*`, `git describe`) sauf `BINDERY_TELEMETRY_FORCE=1`.
  - Transmet uniquement : `install_id` (UUID aléatoire), `version`, `os`, `arch`, `deploy` (détection automatique `unraid` via `HOST_OS=Unraid`, `kubernetes`, `docker`, `binary`, ou surcharge `BINDERY_DEPLOY_METHOD` pour `helm`), `features` (compteurs/booléens de sous-systèmes + **funnel d'onboarding en décalages entiers de jours** `SetupIndexerDay`, `SetupClientDay`, `FirstAuthorDay`, `FirstGrabDay`, `FirstImportDay` sans horodatage identifiant), et `errors` (compteurs 24h + top 5 des **constantes de messages `slog` développeur uniquement**, tronquées à 120 chars, **sans jamais lire les `attrs`**).
  - En retour, le serveur renvoie `latest_version` pour afficher le badge de mise à jour disponible dans l'UI.

---

## 17. Expérience Utilisateur, UI/UX, Internationalisation & Accessibilité

### 17.1 Design System, Thèmes & PWA
- **Thèmes clair & sombre sans flash (anti-FOUC)** (`web/src/theme.ts`, `public/theme-bootstrap.js`) :
  - Lecture synchrone de `localStorage['bindery.theme']` sinon `prefers-color-scheme`, synchronisée avec le script bootstrap pré-peinture (vérifié en CI par `theme.bootstrap.test.ts`), mise à jour dynamique des balises `<meta name="theme-color">` (`#f8fafc` / `#09090b`).
- **4 palettes de couleur d'accentuation** (`ACCENTS` dans `web/src/theme.ts`) : **`emerald`** (défaut), **`blue`**, **`violet`**, **`fuchsia`** (`data-accent` sur `<html>`, persisté sous `bindery.accent`, avec **suite de tests automatisés de contraste WCAG `contrast.test.ts`** qui bloque toute dérive de contraste !).
- **Support PWA installable** (`web/public/manifest.webmanifest`) : `display: standalone`, icônes 192px, 512px et `maskable` 512px, respect du `safe-area` mobile (`bottom-safe-4`, `right-safe-4`).
- **Responsive Mobile-First** : tests Vitest dédiés aux vues mobiles (`SettingsPage.mobile.test.tsx`, `UsersPage.mobile.test.tsx`, `WantedPage.mobile.test.tsx`, `LogsTab.mobile.test.tsx`, `CalibreModals.mobile.test.tsx`).

### 17.2 Internationalisation (i18n — 10 Langues) (`web/src/i18n/index.ts`, `web/src/i18n/locales/*.json`)
- **10 locales présentes** avec découpage en **chunks chargés paresseusement (*lazy-loaded*)** via `import.meta.glob` (seul l'anglais `en.json` est inclus dans le bundle principal pour un démarrage synchrone ; les autres locales représentent ~1/3 du bundle économisé) :
  - Complètes / très avancées : **Anglais (`en`, 3 956 lignes)**, **Norvégien Bokmål (`nb`, 3 440 lignes)**, **Suédois (`sv`, 2 476 lignes)**.
  - Partielles (avec fallback automatique vers `en`) : **Coréen (`ko`, 996 lignes)**, **Français (`fr`, 744 lignes)**, **Espagnol (`es`, 676 lignes)**, **Indonésien (`id`, 670 lignes)**, **Tagalog (`tl`, 670 lignes)**, **Allemand (`de`, 644 lignes)**, **Néerlandais (`nl`, 644 lignes)**.
- **Chaîne de fallback linguistique intelligente** : `no` et `nn` (Nynorsk) basculent automatiquement sur `nb` avant `en`, tout en conservant le tag d'origine pour le formatage natif des dates.
- **Synchronisation `<html lang>`** (`syncDocumentLang`) à l'initialisation et à chaque changement afin que les lecteurs d'écran sélectionnent la bonne voix et que la césure navigateur fonctionne correctement.

### 17.3 Onboarding, Ergonomie & Accessibilité
- **Checklist d'onboarding de premier démarrage (`SetupChecklist.tsx`)** : guide l'utilisateur dans l'ordre exact du pipeline (*Root Folder → Indexer → Download Client → Add Author → Grab Book → First Book Imported*), se rafraîchit au retour de focus onglet (max 1×/min sans re-rendre inutilement une alerte live), disparaît définitivement une fois le premier import réussi (ou dismissible pour les usages catalogue-seul).
- **Toast « Nouveautés après mise à jour » (`WhatsNewToast.tsx`)** : ferme la boucle du badge de mise à jour — détecte un changement de version release via `bindery.lastSeenVersion` (silencieux à la toute première installation et sur builds dev/sha) et affiche un toast avec lien vers la release GitHub.
- **Accessibilité (a11y)** :
  - Gestion rigoureuse de `role="status"`, `aria-label`, `htmlFor` uniques (`useId`), descriptions textuelles visibles sous les puces/badges (car les attributs `title` sont inaccessibles au tactile — ex. `TriggerHints` dans `NotificationsTab.tsx`), prévention des décalages de mise en page (`GeneralTab.layoutShift.test.tsx`), et vérification continue des contrastes couleurs (`contrast.test.ts`).

---

## 18. Particularités Uniques & Fonctionnalités "Pépites" / Cachées dans le Code

L'inspection en profondeur du dépôt révèle un niveau d'ingénierie remarquable et de nombreuses fonctionnalités originales ou méconnues qui distinguent fortement Bindery des autres outils *arr / gestionnaires de livres :

1. **Pair Gating pour Storyteller (`internal/importer/scanner_pair_gating.go`)** : en mode Drop Folder (`external`), Bindery peut retenir un ebook ou un audiobook déjà téléchargé dans l'état dédié `importHeld` jusqu'à l'arrivée de son format jumeau (avec soupape de sécurité par timeout configurable, défaut 72h), afin que les deux fichiers soient déposés **simultanément** dans le ou les dossiers d'ingestion de Storyteller.
2. **Double-pool SQLite + `VACUUM INTO` hors pool + Restauration WAL à froid (`cmd/bindery/main.go`, `internal/backup/backup.go`, `internal/api/backup.go`)** : séparation rigoureuse 1 writer / 4 readers `query_only`, backup sur connexion `mode=ro` isolée, et restauration via `.restore-pending` avec double `integrity_check` pour éliminer le bug classique de corruption par rejeu de frames WAL.
3. **Architecture Calibre Bridge en mode Pull (`/bridge/v1/*`, `internal/calibre/delivery_pull.go`)** : permet à une instance serveur Bindery (NAS/Kubernetes) d'alimenter un Calibre installé sur un ordinateur de bureau derrière NAT sans exposer le poste local, via une file persistante et une authentification Bearer dédiée.
4. **Décodeur binaire Kindle PalmDB/EXTH natif en Go pur (`internal/importer/kindlemeta.go`) & Détection Magic-Bytes (`formatsniff.go`)** : lit titre, auteur, ISBN, langue et **couvertures embarquées** directement depuis les fichiers `.mobi`/`.azw`/`.azw3` sans dépendre de Calibre ni d'aucun outil externe.
5. **Streaming ZIP `zip.Store` à la volée avec filtrage de confidentialité inter-livres (`internal/api/files.go`)** : télécharge les dossiers audiobooks multi-pistes sans compression CPU ni fichier temporaire, tout en empêchant la fuite accidentelle d'autres livres éventuellement présents dans le même répertoire.
6. **Support natif Soulseek (`slskd >= 0.26.0`) cantonné à l'interactif avec garde-fous extrêmes (`internal/downloader/slskd/`, `internal/soulseek/`)** : uniquement recherche interactive et grab manuel, jamais d'auto-grab, plafonds fichiers/volume stricts, et *content-check* automatiquement durci en mode `block`.
7. **Support natif des catalogues nationaux européens & niches spécialisées (`internal/metadata/`)** : BnF (France, SRU/CQL, pacer 1 req/s), DNB (Allemagne, SRU/MARC21 + couvertures MVB), Nasjonalbiblioteket (Norvège, NORAF), **Wikidata/Wikimedia Commons** par ID d'autorité uniquement (jamais par nom), et **RanobeDB** pour obtenir les titres anglais officiels des *light novels*.
8. **Cascade de recherche d'indexeurs ultra-raffinée & Détection de *canned feeds* (`internal/indexer/searcher.go`)** : 4 niveaux de requêtes avec translittération, seconde passe spécifique aux articles élidés français/italiens (`L'`, `D'`), pliage de nombres en toutes lettres, et détection automatique des indexeurs qui renvoient un flux générique récent quand aucun résultat ne correspond.
9. **Docteur de Chemins & Assistant de Remapping (`internal/api/download_client_diagnose.go`, `RemapAssistant.tsx`)** : diagnostic en 8 étapes incluant une **sonde réelle de hardlink** entre dossier de téléchargement et dossier racine, résolvant le problème n°1 des utilisateurs Docker/*arr.
10. **Support Rootless Podman (`pasta`) intégré au moteur SSRF (`PolicyService` + `BINDERY_ALLOW_LINK_LOCAL_SERVICES`)** (`internal/httpsec/ssrf.go`) : autorise sélectivement `169.254.1.2` pour les services configurés par l'admin tout en bloquant les métadonnées cloud et les redirections cross-origin.
11. **Rollback complet des imports Calibre & Audiobookshelf (`internal/calibre/import_rollback.go`, `internal/abs/`, `internal/importrollback/`)** : conserve des snapshots pré-import et une table de provenance permettant de prévisualiser puis d'annuler proprement une importation entière.
12. **Suite de garde-fous d'ingénierie internes (`internal/normdrift/`, `tools/`, `charts/`)** :
    - `internal/normdrift/` : tests de non-dérive garantissant l'invariance Unicode NFC/NFD sur tous les normalisateurs et la pondération additive des noms de famille (ex. interdisant l'auto-match de `"Christopher Ross"` vs `"Christopher Rose"` malgré un score Jaro-Winkler de `0.9750`).
    - `tools/filesize/` : contrôle CI interdisant à tout fichier `.go`/`.ts`/`.tsx` non-test de dépasser **1 500 lignes** (alerte à 1 200) avec une *allowlist* qui ne peut que rétrécir.
    - `tools/regressionrate/` : outil d'analyse `git blame` mesurant le taux réel de régressions introduites par les releases récentes par opposition aux bugs latents anciens.
    - `tools/licensegen/` : génération automatique de `THIRD_PARTY_LICENSES.md` sur l'union de tous les `GOOS` de release + dépendances npm prod, garantissant l'absence de contamination GPL/AGPL.
    - `tools/pingdrift/` : surveille la dérive entre le build en production de `api.getbindery.dev` et le dernier commit du dépôt.
    - `tools/screenshots/` : pipeline automatisé qui peuple une base de démo CC0 (avec couvertures placeholder générées localement) et capture les captures d'écran du README (`make screenshots`).
    - `charts/bindery/templates/log-alert-cronjob.yaml` : CronJob Kubernetes optionnel embarqué dans le chart Helm qui interroge `/api/v1/system/logs?level=warn`, agrège les 3 erreurs les plus fréquentes et envoie une alerte Discord formatée.
13. **Protection KDF anti-OOM & anti-énumération (`internal/auth/password.go`)** : sémaphore global `kdfSlots` plafonnant l'allocation Argon2id à 256 MiB max + `HashOrDummy` égalisant le temps de réponse même pour les comptes SSO sans mot de passe.
14. **Écart doc vs code identifié lors de l'audit** :
    - `docs/API.md` (ligne 935) indique encore que `cutoff` et `upgradeAllowed` des profils de qualité sont non lus, et un commentaire de `web/src/pages/settings/NotificationsTab.tsx` (ligne 16) affirme qu'`EventUpgrade` n'a pas d'émetteur : **dans le code actuel**, l'upgrade automatique des ebooks est entièrement implémenté (`internal/decision/specs.go`, `internal/scheduler/upgrade.go`, `internal/importer/upgrade.go`) et `scanner_import.go:1406` émet effectivement l'événement webhook `upgrade` !
