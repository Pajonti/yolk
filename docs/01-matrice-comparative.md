# 01 — Mise en Parallèle Exhaustive des 4 Applications (18 Domaines)

> **Sources vérifiées dans le code source et la documentation officielle** :
> - **Grimmory** (`grimmory-tools/grimmory` branche `develop` + `grimmory-docs` v3.6.0) — Voir [audit-grimmory.md](annexes/audit-grimmory.md)
> - **Bindery** (`vavallee/bindery` + `docs/`) — Voir [audit-bindery.md](annexes/audit-bindery.md)
> - **Audiobookshelf** (`advplyr/audiobookshelf` v2.39.0 + `audiobookshelf-docs`) — Voir [audit-audiobookshelf.md](annexes/audit-audiobookshelf.md)
> - **Calibre-Web Automated** (`crocodilestick/Calibre-Web-Automated` v4.0.8 + `cwa-wiki`, avec distinction socle **[CW]** vs ajout **[CWA]**) — Voir [audit-calibre-web-automated.md](annexes/audit-calibre-web-automated.md)

**Légende** :
- ✅ **Natif & complet** | 🟡 **Partiel / basique** | 🔌 **Via bridge / outil externe / sidecar** | ❌ **Absent / non supporté**
- ⭐ **Référence retenue pour Yolk** (patron fonctionnel ou technique à privilégier)

---

## Vue Macroscopique : Positionnement & Complémentarité

Les quatre applications couvrent des segments hautement complémentaires du cycle de vie d'une médiathèque littéraire et audio. Aucune des quatre ne couvre à elle seule l'intégralité du spectre :

| Axe stratégique | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Synthèse Yolk |
|---|---|---|---|---|---|
| **Cœur de métier** | Bibliothèque moderne ebooks/comics/PDF/audio/physique + lecteurs + sync liseuses | Acquisition *arr (veille, indexeurs, download, validation, requêtes) | Streaming audio/HLS, outils M4B/chapitres, podcasts, apps mobiles | Gestionnaire Calibre clé en main, conversions universelles, EPUB Fixer, polissage | **Plateforme unifiée couvrant les 4 axes** |
| **Stack Backend** | Java 25 / Spring Boot 4.2 / Hibernate 7 / Flyway | Go 1.26 (`CGO_ENABLED=0`) / Chi | Node 24 / Express 4 / Socket.IO / Sequelize | Python 3.13 / Flask / SQLAlchemy / s6-overlay | **Java 25 / Spring Boot 4 BFF** |
| **Stack Frontend** | Angular 22 (Signals, TanStack) | React 19 / Vite 8 / Tailwind 4 | Nuxt 2 / Vue 2 (gelé, migration React prévue) | Jinja2 / Bootstrap 3 / jQuery | **Vue 3 / TypeScript / Vite / Tailwind** |
| **Base de données** | MariaDB (externe) | SQLite pur Go (double pool WAL) ⭐ | SQLite3 + `libnusqlite3` | 3 SQLite (`metadata.db` + `app.db` + `cwa.db`) | **SQLite embarqué unique (double pool WAL + FTS5)** |
| **Binaires externes** | `ffprobe`, `kepubify`, `libarchive`, `pdfium4j` | Aucun (100 % autonome) | `ffmpeg`, `ffprobe`, `libnusqlite3` (`tone` supprimé) | Calibre 9 (`calibredb`, `ebook-convert`, `ebook-polish`), `kepubify`, ImageMagick, UnRAR, `lsof`, `inotifywait` | **`ffmpeg`/`ffprobe`, `kepubify`, `pdfium4j`, `libarchive` + Calibre CLI toujours embarqué (ADR-01)** |
| **Licence** | AGPL-3.0 | MIT (sans copyleft) | GPL-3.0 | GPL-3.0-or-later | **Apache-2.0 / MIT clean-room (zéro lib copyleft liée, CLI isolés — ADR-11)** |

---

## Domaine 1 — Architecture Runtime, Déploiement & Packaging

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Image Docker unique tout-en-un | 🟡 App unique mais MariaDB externe requise | ✅ `distroless:nonroot` autonome ⭐ | ✅ `node:24-alpine` autonome | ✅ `baseimage-ubuntu` + s6-overlay (lourde avec Calibre) | ✅ **Single Docker Image** (JVM + Vue dist + SQLite) |
| Sous-chemin reverse proxy (`URL_BASE`) | 🟡 Limité | ✅ `BINDERY_URL_BASE` + script externe CSP-safe ⭐ | ✅ `ROUTER_BASE_PATH` + double montage Socket.IO | ✅ `ProxyFix` + `X-Script-Name` | ✅ Support natif `YOLK_BASE_PATH` |
| Tolérance montages NAS (NFS/SMB) | ✅ `DISK_TYPE=NETWORK` (lecture seule, pas d'inotify) | ✅ `pathRemap` + dédup stat anti-hang NFS | ✅ `scannerDisableWatcher` + Webhook NAS `/api/watcher/update` ⭐ | ✅ `NETWORK_SHARE_MODE` + fallback polling auto (WSL2/Docker Desktop) ⭐ | ✅ DB toujours locale + médias compatibles NAS (polling + webhook + mode RO optionnel) |
| Tuning mémoire / GC conteneur | ✅ ShenandoahGC compact + Compact Object Headers (Java 25) + Virtual Threads ⭐ | ✅ Binaire Go faible empreinte | 🟡 Node.js standard | 🟡 Multi-processus Python/Qt6 + watchdog anti-deadlock `SIGUSR1` | ✅ **Java 25 Virtual Threads + ShenandoahGC compact + `-XX:+UseCompactObjectHeaders`** |
| Déchargement reverse proxy (`X-Accel-Redirect`) | ❌ (mais `FileChannel.transferTo` zero-copy) | ❌ | ✅ `USE_X_ACCEL=1` + Socket Unix | ❌ | ✅ `FileChannel.transferTo` + option `X-Accel-Redirect` |
| Arrêt gracieux drainant les jobs | 🟡 Standard Spring | ✅ 2 fenêtres sérielles (10s HTTP + 15s jobs) ⭐ | 🟡 Standard Express | 🟡 s6-overlay + `cwa-process-recovery` | ✅ Arrêt gracieux 2 phases (HTTP puis workers/FFmpeg) |
| CLI de diagnostic / maintenance embarqué | ❌ | ✅ `healthcheck`, `db-check`, `db-repair`, `migrate`, `reconcile-series` ⭐ | ❌ | ✅ `cover-enforcer`, `convert-library`, `kindle-epub-fixer`, `check-cwa-services` | ✅ Sous-commandes CLI Yolk (`healthcheck`, `db-check`, `db-repair`, `backup`, `migrate`) |

---

## Domaine 2 — Modèle de Domaine & Entités

| Concept / Entité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Modèle Unifié Yolk |
|---|---|---|---|---|---|
| Séparation Œuvre logique ↔ Fichiers physiques | ✅ `Book` ↔ `BookFile` (1:N, formats alternatifs + supplémentaires + dossiers audio) ⭐ | ✅ `Author → Book (Work) → Editions (1:N) + BookFiles (1:N)` ⭐ | 🟡 `LibraryItem → Book` (`audioFiles[]` + 1 `ebookFile` + `libraryFiles[]`) | 🟡 `Books` ↔ `Data` (1:N formats, sans distinction logique/supplémentaire) | ✅ **`Work` → `Edition` (1:N) + `MediaFile` (1:N : primary/alternative/supplementary/folder-audio)** |
| Double emplacement Ebook + Audiobook sur 1 œuvre | ✅ Multi-formats + **double couverture indépendante** livre/audio ⭐ | ✅ **Slots indépendants `ebook` / `audiobook` (`media_type=both`)** ⭐ | ✅ Audio + 1 Ebook principal sur même `Book` | 🟡 Coexistence formats dans `Data` sans logique dual-slot | ✅ **Slots indépendants Ebook / Comic / Audiobook + double couverture** |
| Livres physiques (sans fichier) | ✅ `isPhysical=true` + import ISBN masse ⭐ | 🟡 Statut `wanted`/`skipped` (pas de notion "possédé en papier") | ❌ | ❌ | ✅ Support natif `isPhysical` + import ISBN scanneur |
| Podcasts & Épisodes | ❌ | ❌ | ✅ `Podcast` ↔ `PodcastEpisode` (1:N) ⭐ | ❌ | ✅ Entités `Podcast` & `PodcastEpisode` natives |
| Métadonnées Comics dédiées | ✅ `ComicMetadata` + créateurs par 6 rôles + personnages/équipes/lieux/arcs ⭐ | ❌ | 🟡 Lecture basique `ComicInfo.xml` | 🟡 Via `comicapi` vers champs génériques | ✅ Extension `ComicMetadata` complète (modèle Grimmory) |
| Auteurs & Narrateurs | ✅ `Author` enrichissable (bio, photo, ASIN, `sortName`, 4 verrous) + `narrator` texte | ✅ `Author` + `author_aliases` + `author_identifiers` multi-providers + `preferred_narrators` ⭐ | ✅ `Author` (bio, photo, ASIN, scopé par biblio) + `narrators[]` gérables | ✅ `Authors` (`name`, `sort`, `link`) | ✅ `Contributor` / `Author` (alias, multi-IDs, bio, photo, verrous) + `Narrator` entité dédiée |
| Séries multi-valeurs & positions décimales | 🟡 1 série/livre (`seriesName`, `seriesNumber` Float, `seriesTotal`) | ✅ `N:N` `series_books` + `series_aliases` + `series_monitoring` + `series_exclusions` ⭐ | ✅ `N:N` `bookSeries` (`sequence` Float/String) | 🟡 1 série/livre (`series` + `series_index`) | ✅ **Relation `N:N` `work_series` avec position décimale, alias, statut et veille** |
| Verrouillage granulaire des champs | ✅ 46 verrous Livre + 24 verrous Comic + 4 verrous Auteur ⭐ | ✅ `locked_fields` JSON sur Livres ET Éditions ⭐ | ❌ (option globale `preferMatched` uniquement) | ❌ | ✅ `locked_fields` JSON uniforme sur `Work`, `Edition`, `ComicMetadata`, `Author` |
| Colonnes / Champs personnalisés | ❌ (taxonomies fixes : categories, tags, moods) | ❌ (tags supprimés en migration `049`) | 🟡 Tags/Genres libres | ✅ **Calibre `CustomColumns`** typées (text, int, float, bool, enum, date, rating, series) ⭐ | ✅ Taxonomies riches (Genres, Tags, Moods) + **Custom Fields typés** |
| Historique de checksums fichiers | 🟡 2 empreintes (`initialHash`, `currentHash`) | ❌ | 🟡 Inode (`ino`) uniquement | ✅ **Historique illimité `book_format_checksums` (partialMD5)** ⭐ | ✅ **Inode + table historique illimitée `file_checksums` (partialMD5 + SHA-256 optionnel)** |

---

## Domaine 3 — Formats Médias & Pipelines de Traitement Fichiers

| Fonctionnalité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Formats Ebooks | EPUB, MOBI, AZW, AZW3, FB2 | EPUB, MOBI, AZW, AZW3, FB2, DJVU, LIT, RTF, TXT (+ KEPUB/PRC) | EPUB, MOBI, AZW3 | 33 formats (incl. KEPUB, KFX, ACSM, DOCX, ODT, CHM, HTML, DJVU, TXT, RTF...) ⭐ | ✅ **Tous les 33 formats** (Calibre CLI + plugins embarqués par défaut) |
| Formats Comics & PDF | PDF, CBZ, CBR, CB7 | PDF, CBZ, CBR, DJVU | PDF, CBZ, CBR | PDF, CBZ, CBR, CBT, CB7, CBC | ✅ PDF, CBZ, CBR, CB7, CBT, DJVU |
| Formats Audio | M4B, M4A, MP3, OPUS (mono-fichier & dossier multi-pistes) | M4B, M4A, MP3, FLAC, OGG, OPUS | **20 extensions** (M4B, MP3, M4A, FLAC, OPUS, OGG, AAC, WMA, WAV, AIFF, WEBM, MKA, CAF...) ⭐ | MP3, MP4, OGG, OPUS, WAV, FLAC, M4A, M4B (ingest CWA sur M4B/M4A/MP4) | ✅ Les 20 formats audio (probing `ffprobe`, mono-fichier + dossier multi-disques) |
| Détection format par Magic Bytes | ✅ Apache Tika (`MimeDetector`) ⭐ | ✅ `formatsniff` 512 octets ⭐ | 🟡 Extension + `ffprobe` | 🟡 Extension + validation MIME upload | ✅ Détection magic bytes (Tika + `formatsniff` dédié) |
| Parsing métadonnées embarquées | ✅ EPUB OPF/Calibre, PDF XMP (`pdfium4j`), `ComicInfo.xml`, MOBI/AZW3 EXTH binaire pur Java, FB2, Audio (`jaudiotagger`+`ffprobe`) ⭐ | ✅ EPUB OPF, Kindle PalmDB/EXTH pur Go, Audio (`dhowden/tag`) — lecture seule stricte | ✅ Audio 37+ tags + **OverDrive MediaMarkers XML**, EPUB, `ComicInfo.xml`, OPF, NFO, `desc.txt`/`reader.txt`, `metadata.json` ⭐ | ✅ EPUB, `comicapi` (CIX/CBI), `mutagen` audio, PDF (`pypdf`), FB2 | ✅ Extracteurs natifs Java/FFprobe couvrant **tous** ces formats + NFO/OPF/Sidecar/OverDrive MediaMarkers |
| Écriture métadonnées dans les fichiers | ✅ EPUB, PDF (XMP), CBX (`ComicInfo.xml` + conv. CBR/CB7→CBZ), Audio (`jaudiotagger`) + `.bak` rollback ⭐ | ❌ **Interdit par design** (préserve hardlinks/seeding) | ✅ Audio (`ffmpeg` `FFMETADATA1` + pochette + chapitres, queue sérialisée + backup) ⭐ | ✅ **Cover & Metadata Enforcer** (`ebook-polish -c -o -U` + upgrade EPUB2→EPUB3) ⭐ | ✅ **Écriture opt-in sécurisée `SAFE_COPY_ON_WRITE` (`nlink > 1` → CoW)** : natif EPUB/PDF/CBX/FFmpeg + `ebook-polish -U` (EPUB3/AZW3) |
| Fichiers Sidecar | ✅ `<book>.metadata.json` (5 statuts sync) ⭐ | ✅ `metadata.opf` atomique (marqueur `bindery:generator`) | ✅ `metadata.json` (`storeMetadataWithItem`) | ✅ `metadata.opf` (`TaskBackupMetadata`) | ✅ Support lecture/écriture `metadata.json` ET `metadata.opf` (stratégie configurable par biblio) |
| Conversion de formats Ebook | 🟡 EPUB→KEPUB & CBX→EPUB→KEPUB à la volée (Kobo), CBR/CB7→CBZ | ❌ | ❌ | ✅ **Universelle** (`ebook-convert` + `kepubify`) : manuelle, Auto-Convert à l'ingest, **Convert Library** en masse ⭐ | ✅ **Complète dès l'image unique** : `kepubify`, CBX→EPUB→KEPUB, CBR/CB7→CBZ + conversions universelles 33 formats via `ebook-convert` |
| Kindle EPUB Fixer (réparation EPUB) | ❌ | ❌ | ❌ | ✅ **Kindle EPUB Fixer 2.0** (UTF-8, `<body id>`, `container.xml`, `<dc:language>`, `<img>` vides + réparation à la volée web) ⭐ | ✅ **Moteur natif Java EPUB Fixer** (portage pur Java sans dépendance Python !) |
| Outils Audio (Merge M4B, Chapitres) | ❌ (lecture chapitres uniquement) | ❌ (aplatissement multi-disques uniquement) | ✅ **Encodeur/Fusion M4B** (presets Copy/AAC/OPUS), **Embed Metadata FFmpeg**, **Éditeur de chapitres complet** (pré-écoute, verrouillage, motifs, Audnexus) ⭐ | ❌ | ✅ **Suite complète outils audio FFmpeg** (Merge M4B, Embed Metadata/Cover/Chapters, Éditeur de chapitres avancé) |
| Organisation & Renommage Disque | ✅ `PathPatternResolver` (blocs conditionnels, modificateurs, UTF-8 byte-safe, déplacement transactionnel, `moveFilesToLibraryPattern`) ⭐ | ✅ Templates livre/audio/piste, `{ ({Year}) }`, preview & apply par Livre/Auteur/Biblio, hardlink/copy/move/external, `flatten_multi_disc` ⭐ | 🟡 Placement à l'upload uniquement | 🟡 Structure fixe Calibre `Author/Title (id)` | ✅ Moteur unifié de templates conditionnels + Preview/Apply + modes `hardlink`/`copy`/`move`/`external` + `flatten_multi_disc` |
| Gestion des Couvertures | ✅ **Double couverture** (livre/audio), **Smart Cropping**, **Générateur procédural Java2D**, DuckDuckGo SSE, bulk upload/regen ⭐ | ✅ Proxy anti-SSRF cache 30j/2Go, magasin permanent, extraction embarquée | ✅ `ffmpeg` multi-tailles WebP/JPEG cache, `storeCoverWithItem`, méta-recherche WebSocket (`best`/`all`/AudiobookCovers) | ✅ **Thumbnail System 2.0** (OG/SM/MD/LG WebP/JPEG + mosaïques 4 couvertures séries) ⭐ | ✅ Double couverture + thumbnails WebP multi-tailles + mosaïques séries + Smart Crop + Générateur procédural + proxy anti-SSRF |
| Détection & Résolution des Doublons | ✅ 5 signaux Union-Find (ISBN, ExternalID, Title+Author, Dir, Filename) + Attach/Detach ⭐ | ✅ Détection par règles typées par auteur + Undo exclusion | ❌ | ✅ **Index persistant incrémental + 6 stratégies auto/manuelles** (`newest`, `oldest`, `merge`, `highest_quality_format`, `most_metadata`, `largest_file_size`) + dry-run + backup ⭐ | ✅ **Fusion des deux** : détection 5 signaux Union-Find + index incrémental + 6 stratégies auto-résolution + Attach/Detach + dry-run/backup |

---

## Domaine 4 — Ingestion, Scan, Surveillance & Migrations

| Fonctionnalité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Surveillance disque temps réel (Watcher) | ✅ `WatchService` + debounce dossiers + **`PendingDeletionPool` (détection déplacements par fingerprint)** ⭐ | ❌ (scan planifié uniquement) | ✅ `watcher` + stabilisation `mtimeMs` 600s + **Webhook NAS `/api/watcher/update`** + **réconciliation inode** ⭐ | ✅ `inotifywait` + `lsof` + bascule auto **polling** (`watch_fallback.py`) sur NFS/WSL2 ⭐ | ✅ Watcher hybride (NIO `WatchService` / polling NAS) + stabilisation + Webhook NAS + suivi déplacements (inode + fingerprint) |
| Modes de regroupement bibliothèque | ✅ `BOOK_PER_FILE` vs `BOOK_PER_FOLDER` + **Audio Absorption** ⭐ | ✅ Dossier livre / multi-disques | ✅ Hiérarchie `/Auteur/Série/Titre/`, `isFile`, `audiobooksOnly`, multi-disques `CD01` | 🟡 Calibre strict (`Author/Title (id)`) | ✅ `BOOK_PER_FILE` / `BOOK_PER_FOLDER` + Audio Absorption + parsing dossier ABS (`[ASIN]`, `{Narrator}`, `YYYY -`, `CD01`) |
| Sas de quarantaine / Auto-Ingest | ✅ **BookDrop** (revue côte-à-côte, bulk edit, extracteur regex ReDoS-safe 5s, finalisation) ⭐ | ✅ Dossiers sources + **Adoption (`unmatched_units`) avec Undo CAS** + Import manuel *Match All* ⭐ | ❌ (upload direct uniquement) | ✅ **Auto-Ingest** (`/cwa-book-ingest` : auto-convert → EPUB fixer → auto-metadata → **auto-send par sous-dossier utilisateur** → backup/zip) ⭐ | ✅ **Yolk Drop / Ingest** à double mode configurable : **Automatique sans friction** (style CWA) OU **Revue interactive** (style BookDrop) + **Adoption des fichiers non reconnus** |
| Upload Web | ✅ Direct en biblio ou vers BookDrop (jusqu'à 1 Go) + remplacement contenu + fichiers additionnels | ❌ | ✅ **Drag & Drop dossiers entiers (`webkitdirectory`)** + Auto-Fetch avant placement + anti-collision 409 ⭐ | ✅ Multi-fichiers routé atomiquement vers le pipeline Auto-Ingest (`.cwa.json` pour formats additionnels) ⭐ | ✅ Drag & Drop fichiers **et dossiers**, routage unifié dans le pipeline Yolk Drop/Ingest, upload formats alternatifs/supplémentaires |
| Importateurs & Migrations externes | 🟡 Import massif ISBN (physiques) + lecture tags Calibre | ✅ **7 importateurs** : Readarr, Goodreads CSV (2 phases), Authors CSV, Calibre (RO + **rollback**), ABS (**checkpoint + rollback**), BookOrbit, Hardcover Import Lists ⭐ | 🟡 Import OPML podcasts | ✅ Auto-Library `metadata.db` + Google Drive sync | ✅ **Suite complète de migrations avec prévisualisation & rollback** : Calibre (`metadata.db`), Readarr, Audiobookshelf, Grimmory, Goodreads CSV, Authors CSV, ISBN masse, OPML |

---

## Domaine 5 — Acquisition, Veille & Automatisation (*arr & Requêtes)

| Fonctionnalité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Veille auteurs & séries | ❌ | ✅ `author.monitored` (5 modes : `all`, `future`, `latest`, `none`, `series`), `author-discovery` (`bookAnnounced`), `series-monitoring` (`upcoming`/`all`, `book_search_holds`) ⭐ | ❌ (podcasts uniquement) | ❌ | ✅ **Moteur d'acquisition complet (modèle Bindery)** activable/désactivable par module |
| Indexeurs & Prowlarr | ❌ | ✅ Newznab, Torznab, **sync Prowlarr** (incl. `100xxx` MAM), cascade 4 niveaux (articles élidés FR/IT, pliage nombres, détection *canned feeds*), quota 24h, cooldown 1h→24h, `freeleechOnly`, épinglage client ⭐ | ❌ | ❌ (délégué à Shelfmark) | ✅ Newznab / Torznab / Sync Prowlarr + cascade intelligente + quotas & cooldowns |
| Profils Qualité, Métadonnées & Délais | ❌ | ✅ `QualityProfile` (formats ordonnés, tailles, **ebook upgrades + cutoff + remove_replaced**), `MetadataProfile` (langues, popularité, filtres), `DelayProfile` (Usenet vs Torrent, bypass max quality) ⭐ | ❌ | ❌ | ✅ Profils Qualité (étendus aux audiobooks/comics), Métadonnées et Délais |
| Moteur de scoring & recherche interactive | ❌ | ✅ Scoring composite (format, langue, RETAIL/UNABRIDGED, narrateur, MiB/min, ISBN/ASIN, seeders), vue `results` + **`filtered` avec motifs & grab manuel** + audit trail ⭐ | ❌ | ❌ | ✅ Moteur de décision transparent (acceptés + filtrés explicables + override manuel) |
| Clients de téléchargement | ❌ | ✅ **7 clients** : SABnzbd, NZBGet, qBittorrent, Transmission (info-hash), Deluge, rTorrent (HTTP/SCGI), **`slskd` (interactif uniquement)** + **Docteur de Chemins 8 étapes & sonde hardlink** ⭐ | ❌ | ❌ | ✅ Les 7 clients + **Path Doctor / Hardlink Probe** + `pathRemap` |
| File active, Stalls, Validation & Blocklist | ❌ | ✅ **FSM 11 états**, détection stall/magnet (garde panne >50%), validation `formatsniff` + langue (vote audio 50 pistes) + *Content Check* (`off`/`warn`/`block`), ZIP Usenet durci, blocklist `book`/`release`, **Reject Import 1-clic**, **Pair Gating Storyteller** ⭐ | ❌ | ❌ | ✅ FSM typée + validation post-download complète + blocklist scopée + Reject Import + Pair Gating |
| Requêtes utilisateurs & Approbation | ❌ | ✅ Rôle `requester` isolé (allowlist fermée + double rate-limiter), choix format + langue, plafond pending, **auto-approbation + quota quotidien UTC**, élargissement de format sur livre existant, délégation `forUser` ⭐ | ❌ | ❌ | ✅ **Système de requêtes intégré** (compatible comptes lecteurs restreints + délégation API externe) |

---

## Domaine 6 — Métadonnées & Enrichissement Externe

### Tableau comparatif des 21 Fournisseurs de Métadonnées (Union des 4 Apps)

| Fournisseur | Spécialité | Grimmory | Bindery | Audiobookshelf | CWA | Cible Yolk |
|---|---|---|---|---|---|---|
| **Open Library** | Généraliste gratuit | ✅ (180 req/m) | ✅ (primaire défaut) | ✅ | ❌ | ✅ Intégré |
| **Google Books** | Généraliste / ISBN | ✅ (clé opt., langue) | ✅ (quota jour) | ✅ | ✅ **[CW]** | ✅ Intégré |
| **Hardcover** | Moderne, séries, moods, éditions | ✅ (GraphQL) | ✅ (GraphQL, listes, batch) | 🔌 Custom | ✅ **[CWA]** (éditions + scoring) | ✅ Intégré (complet : livres, éditions, séries, listes, sync) |
| **Audible** | Audiobooks (10 régions) | ✅ (10 domaines) | ✅ (ASIN) | ✅ (10 régions + durée) | ❌ | ✅ Intégré (10 régions + matching durée) |
| **Audnexus** | Auteurs + Chapitres + ASIN | ✅ (auteurs + auto-match SSE) | ✅ (10 régions) | ✅ (auteurs + chapitres + livres) | ❌ | ✅ Intégré (livres, auteurs, chapitres) |
| **Amazon** | Généraliste + avis publics | ✅ (22 domaines + avis) | ❌ | ❌ | ✅ `.com` **[CW]** + `.co.jp` **[CWA]** | ✅ Intégré (opt-in, multi-domaines + avis) |
| **Goodreads** | Généraliste + avis + notes | ✅ (AppSync GraphQL + avis) | ❌ (CSV import seul) | 🔌 Custom | 🟡 Bio auteur **[CW]** | ✅ Intégré (opt-in) |
| **Apple Books / iTunes** | Ebooks, Audiobooks & Podcasts | ✅ (Apple Books) | ❌ | ✅ (iTunes livres + **31 régions podcasts**) | ❌ | ✅ Intégré (livres + podcasts) |
| **ComicVine** | Comics / BD (personnages, créateurs) | ✅ (complet) | ❌ | ❌ | ✅ **[CW]** | ✅ Intégré (complet → `ComicMetadata`) |
| **BnF** (France) | Catalogue francophone (SRU/CQL) | ❌ | ✅ (pacer 1 req/s) ⭐ | ❌ | ❌ | ✅ Intégré (essentiel pour FR !) |
| **DNB** (Allemagne) | Catalogue germanophone (SRU/MARC21 + MVB) | ❌ | ✅ ⭐ | ❌ | ✅ **[CWA]** | ✅ Intégré |
| **Nasjonalbiblioteket** | Catalogue norvégien (NORAF) | ❌ | ✅ | ❌ | ❌ | ✅ Intégré (opt-in) |
| **Wikidata / Wikimedia** | Bios & photos auteurs (ID autorité, CC) | ❌ | ✅ (par ID autorité) ⭐ | ❌ | ❌ | ✅ Intégré |
| **RanobeDB** | Light Novels japonais | ✅ (romaji/notes) | ✅ (titres EN stricts) | ❌ | ❌ | ✅ Intégré |
| **Kobo Books** | Catalogue multi-pays HD | ❌ | ❌ | ❌ | ✅ **[CWA]** (`curl_cffi`) | ✅ Intégré (opt-in) |
| **Douban** | Catalogue sinophone + avis | ✅ (+ avis) | ❌ | ❌ | ✅ **[CW]** | ✅ Intégré (opt-in) |
| **LubimyCzytać** | Catalogue polonais | ✅ | ❌ | 🔌 Custom | ✅ **[CW]** | ✅ Intégré (opt-in) |
| **FantLab** | SFFF russophone | ❌ | ❌ | ✅ | ❌ | ✅ Intégré (opt-in) |
| **LitRes / IBDb / Google Scholar** | Russophone / IBDb / Académique | ❌ | ❌ | ❌ | ✅ **[CWA/CW]** | 🟡 Opt-in (ou via Custom Provider) |
| **AudiobookCovers & DuckDuckGo** | Recherche dédiée couvertures & photos | ✅ DuckDuckGo SSE ⭐ | ❌ | ✅ AudiobookCovers + `best`/`all` WS ⭐ | ❌ | ✅ Les deux en streaming SSE |
| **Custom Metadata Providers** | Extensibilité communautaire | ❌ | ❌ | ✅ **Spec OpenAPI 3.0** ⭐ | ❌ | ✅ **Spec OpenAPI 3.0 compatible ABS !** |

### Moteur d'enrichissement & gestion des métadonnées

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Matrice de priorité par champ | ✅ **43 champs × cascade `p1→p4`** + surcharges par bibliothèque ⭐ | 🟡 Primaire + enrichisseurs globaux | 🟡 Précédence 6 sources locales par biblio | 🟡 Hiérarchie globale + 9 cases champs | ✅ **Matrice champ × cascade `p1→p4` + précédence locale + surcharge par bibliothèque** |
| Mode revue avant application | ✅ `MetadataFetchJob` + `Proposal` (Accepter/Rejeter) ⭐ | ✅ `abs_metadata_conflicts` + `abs_review_queue` | ❌ (Quick Match direct) | ✅ `HardcoverMatchQueue` (seuil confiance 0.85, top 5) ⭐ | ✅ Mode direct, mode Smart (seuils confiance), ET file de révision avant application |
| Recherche interactive streaming | ✅ SSE multi-providers + diff avant/après ⭐ | ✅ Fan-out + `SafeToBind` | ✅ WS pour couvertures | ✅ Parallèle + sélecteur champs mémorisé + **exploration d'éditions** | ✅ Streaming SSE multi-providers + exploration d'éditions + sélection granulaire champs |
| Score de complétude | ✅ Pondéré configurable + recalcul + filtre ⭐ | ❌ | 🟡 Filtre 14 champs `missing` | 🟡 Score interne `most_metadata` doublons | ✅ Score pondéré configurable + filtre champs manquants |
| Metadata Manager (nettoyage taxonomies) | ✅ **7 taxonomies** : fusionner, renommer, **séparer**, supprimer, **Select Similar** ⭐ | ✅ Relink auteurs (unit/bulk), fusion séries | ✅ Renommer/supprimer Tags, Genres, Narrateurs + fusion auto auteurs | 🟡 Inline edit table | ✅ **Metadata Manager complet** (fusion, renommage, split, select-similar, relink provider) |
| Avis publics communautaires | ✅ Amazon, Goodreads, Douban (spoiler, max, auto-download) ⭐ | ❌ | ❌ | ❌ | ✅ Optionnel (téléchargement auto/manuel, verrouillable) |

---

## Domaine 7 — Bibliothèques, Organisation, Collections & Étagères

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Multi-bibliothèques & multi-chemins | ✅ Multi-biblios × multi-`LibraryPath`, icône Lucide/SVG, formats autorisés/prioritaires ⭐ | ✅ Multi-`RootFolders` (ebook/audiobook/both) | ✅ Multi-biblios typées (`book`/`podcast`) × multi-`LibraryFolder`, 17 icônes, ordre custom ⭐ | ❌ (1 seule `metadata.db`, biblios virtuelles par restrictions) | ✅ **Multi-bibliothèques typées** (`book`, `comic`, `audiobook`, `podcast`, `mixed`) × multi-racines + bibliothèques virtuelles |
| Étagères manuelles (Shelves) | ✅ Privées/publiques, icônes SVG, étagère spéciale Kobo, vue "Non classés" ⭐ | ❌ | 🟡 = `Collections` (partagées, ordonnées) | ✅ Privées/publiques, **ordre manuel**, Kobo & OPDS sync ⭐ | ✅ **Étagères unifiées** (privées/publiques, ordonnables manuellement, icônes, cibles Kobo/OPDS/RSS, vue "Non classés") |
| Playlists d'écoute | ❌ | ❌ | ✅ Privées, ordonnées, **polymorphes (audiobooks + épisodes podcasts)**, conversion depuis collection ⭐ | ❌ | ✅ **Playlists polymorphes** (audiobooks + épisodes podcasts + file d'attente) |
| Magic Shelves / Smart Shelves | ✅ **56 champs × 19 opérateurs** (groupes récursifs AND/OR, **`seriesGaps`, `seriesStatus`, `seriesPosition: next_unread`, `metadataPresence`**, dates relatives), privées/publiques ⭐ | ❌ | ❌ | ✅ **15 champs**, 5 templates système, cache 2 niveaux, **sync Kobo & OPDS** ⭐ | ✅ **Magic Shelves unifiées** : moteur 60+ champs × 20 opérateurs (Grimmory) + templates système & cache 2 niveaux (CWA) + exposition **Kobo, OPDS, Komga & Dashboard** |
| Séries avancées | ✅ Collapse Series, navigateur dédié, `seriesGaps` | ✅ **Entité 1er ordre** : alias, fusion, **Hardcover diff & 1-clic fill**, veille ⭐ | ✅ Multi-séries, Collapse Series + Sub-Series, masquer de *Continue Series*, RSS de série ⭐ | ✅ Mosaïques 4 couvertures | ✅ Fusion totale : multi-séries, mosaïques, collapse, détection trous (`seriesGaps`), diff/fill, veille, RSS |

---

## Domaine 8 — Navigation, Découverte, Recherche & Filtrage

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Accueil / Dashboard personnalisable | ✅ **8 types de carrousels** réordonnables par utilisateur (Continue Reading, Continue Listening, Latest, Finished, Random, Library, Shelf, Magic Shelf) ⭐ | ✅ Stats collection, Year-in-Review, séries presque complètes, santé | ✅ **9 étagères auto** (`continue-listening`, `continue-reading`, `continue-series`, `recently-added`, `recent-series`, `discover`, `listen-again`, `read-again`, `newest-authors` + 4 podcasts) ⭐ | 🟡 Pages fixes + bandeau Random | ✅ **Dashboard modulaire combiné** (étagères intelligentes ABS + carrousels personnalisables Grimmory + widgets veille/santé Bindery) |
| Recherche unifiée & Full-Text | ✅ Multi-champs + `search_text` + **Command Palette globale (`Cmd/Ctrl+K`)** ⭐ | ✅ Locale (pliage diacritiques) + live multi-providers | ✅ Globale multi-entités via **`libnusqlite3` `unaccent()` intelligent** ⭐ | ✅ Simple (`unidecode`) + **Recherche avancée combinée (inclure/exclure)** | ✅ **SQLite FTS5 (`unicode61 remove_diacritics 2`) + Command Palette globale + Recherche avancée combinée** |
| Facettes, Filtres & Tris | ✅ **30 facettes (`AND`/`OR`/`NOT` + exclusion)** × **31 tris** (dont **`random` paginable avec graine**), **Keyset pagination** ⭐ | ✅ Filtres persistés en URL | ✅ 18 groupes de filtres (dont 14 `missing`) × 14 tris (préfixes ignorés `the`/`a`) | ✅ 15 vues taxonomies + 12 tris mémorisés | ✅ Facettes multi-logiques (`AND`/`OR`/`NOT`) + filtres `missing` + tris avec préfixes ignorés + `random` paginable + keyset pagination |
| Vues Catalogue & Tableau Power-User | ✅ Grille (densité variable) + **Vue Tableau TanStack** (colonnes + largeurs persistées) ⭐ | ✅ Grille/Liste, calendrier sorties (`/calendar`) | ✅ Étagère bois (`STANDARD`) vs Grille moderne (`DETAIL`) + **slider taille couvertures live** | ✅ Grille + **Vue Table inline-editable (`x-editable`)** + `Shift+Clic` ⭐ | ✅ Grille (densité + mode étagère) + Vue Tableau TanStack (édition inline + colonnes/largeurs persistées) + Vue Calendrier sorties |
| Moteur de Recommandations / Découverte | ✅ **Embeddings 128-dim (Feature Hashing + Jaccard/Cosinus)** → 25 livres similaires locaux ⭐ | ✅ **Discover** (recommandations externes à acquérir avec dismiss/exclude) ⭐ | ✅ Étagère `Discover` (1er tome non commencé) | ✅ Vue `/discover` aléatoire | ✅ **Double moteur** : Similaires dans ma bibliothèque (vecteurs locaux) + Découverte externe à acquérir (recommandations *arr) |
| Actions en lot (Bulk) | ✅ 10 actions (étagères, statut, edit bulk / un-par-un, fetch, lock, covers, file mover, attach, reset, delete) + Select All filtré ⭐ | ✅ Bulk edit/monitor/delete/relink auteurs | ✅ `Shift+Clic` + 9 actions (Play queue, status, collection, **Map Details Overwrite/Append**, delete soft/hard, quick match, embed metadata, rescan, ZIP 40 items) ⭐ | ✅ `Shift+Clic` + Merge, Edit, Archive, Read, Delete, Shelf, **Exchange Author↔Title** | ✅ Barre d'actions par lot unifiée (`Shift+Clic` + Select All sur requête filtrée) réunissant toutes les actions des 4 apps |

---

## Domaine 9 — Lecteur Ebook / PDF / Comics Intégré (Web Reader)

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Moteur Ebook (EPUB, MOBI, AZW3, FB2) | ✅ **Foliate.js + streaming EPUB ressource par ressource** (`/epub/{id}/file/{*path}`) ⭐ | ❌ | 🟡 `epub.js` 0.3.88 (EPUB) + parser JS basique (MOBI/AZW3 sans sync) | 🟡 `epub.js` ancien (EPUB/KEPUB) | ✅ **Foliate.js + Streaming EPUB ressource par ressource** (EPUB, KEPUB, MOBI, AZW3, FB2) |
| Personnalisation typographie & thèmes | ✅ Paginé/Scroll, Fixed-Layout, 1-10 col, marges, césure, justification, **polices custom uploadées (10/user)**, **26 thèmes (13 × Clair/Sombre + AMOLED)**, portée Globale ou Par Livre ⭐ | ❌ | 🟡 3 thèmes, Serif/Sans, échelle, interligne, graisse (`textStroke`), 1/2 pages, sandbox JS configurable | 🟡 4 thèmes, 5 polices, 75-200%, 1/2 col | ✅ Suite complète Grimmory + contrôle `allowScriptedContent` (ABS) + portée Globale/Par livre |
| Annotations, Surlignages, Notes & Signets | ✅ **4 styles × 5 couleurs** (CFI), **Notes ancrées V2 (6 couleurs)**, Signets, recherche intra-livre, popover temps restant ⭐ | ❌ | 🟡 Recherche intra-livre par chapitre, 0 annotations | 🟡 1 bookmark serveur seul, 0 annotations/recherche | ✅ Surlignages multi-styles/couleurs + Notes ancrées + Signets + Recherche plein texte intra-livre + temps restant |
| Moteur PDF | ✅ **`@embedpdf/pdfium` WASM** + double mode **`book` vs `document`** (annotations synchronisées en DB + **sauvegarde PDF annoté sur serveur**) + `pdfium4j` natif ⭐ | ❌ | 🟡 `@teckel/vue-pdf` basique (zoom, liens internes) | ✅ **Mozilla PDF.js moderne** (miniatures, outline, calques, recherche, rotation, modes scroll, mot de passe) | ✅ **`@embedpdf/pdfium` WASM isolé en iframe COOP/COEP** (modes `book`/`document` + save-back serveur — ADR-06) |
| Moteur Comics / Mangas | ✅ **CBZ/CBR/CB7** : pré-lecture dimensions 64 Ko, Canvas, 5 fit modes, **Paginé / Infini / Webtoon `LONG_STRIP`**, Double page + split paysage, **RTL Manga**, **Loupe (`M`)**, **Diaporama (`P`)**, **Nav inter-tomes**, Signets & Notes par page ⭐ | ❌ | 🟡 `libarchive.js` WASM (CBZ/CBR), zoom, **inspecteur `ComicInfo.xml`**, téléchargement page courante | 🟡 `kthoom` (CBZ/CBR/CBT) : Long Strip, RTL, **rotation 90° & miroir H/V** | ✅ Lecteur CBX Grimmory + **rotation/miroir** (CWA) + **inspecteur `ComicInfo.xml` & téléchargement page** (ABS) |
| Lecteurs TXT & DJVU | ❌ | ❌ | ❌ | ✅ Lecteur TXT paginé + DJVU HTML5 **[CW]** | ✅ Lecteur TXT léger + DJVU optionnel |
| Lecture + Écoute simultanée | ❌ | ❌ | ✅ **Superposition Ebook au-dessus du lecteur Audio (`-164px`)** ⭐ | ❌ | ✅ **Mode hybride Lire + Écouter simultané** (et support futur EPUB3 Media Overlays / TTS) |

---

## Domaine 10 — Lecteur Audio & Streaming

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Direct Play (HTTP Range) | ✅ Zero-copy `FileChannel.transferTo` (RFC 7233 + ETag), mono-fichier & multi-pistes ⭐ | 🟡 Download HTTP Range + **ZIP `zip.Store` streamé** pour multi-pistes | ✅ Direct Play multi-pistes + `X-Accel-Redirect` + bascule auto HLS si erreur décodage ⭐ | 🟡 SoundManager2 HTML5 basique (mono-fichier) | ✅ Direct Play zero-copy `FileChannel.transferTo` + multi-pistes transparent + ZIP `Store` download |
| Transcodage / Remux HLS dynamique | ❌ | ❌ | ✅ **FFmpeg HLS VOD 6s MPEG-TS**, `-c:a copy` avec repli auto AAC, **seek dynamique (`stream_reset`)**, suivi progression segments, `hls.js` + iOS natif ⭐ | ❌ | ✅ **Moteur HLS FFmpeg complet (modèle ABS)** pour compatibilité universelle (FLAC/WMA/OPUS/Safari) |
| Reprise cross-device temps réel | 🟡 Sauvegarde périodique REST | ❌ | ✅ **Socket.IO temps réel** : seek silencieux si pause sur autre appareil, alerte multi-sessions simultanées, sync sessions locales hors-ligne (`/session/local-all`) ⭐ | ❌ | ✅ **Reprise temps réel WebSocket** + gestion conflits multi-sessions + sync sessions hors-ligne |
| Vitesse, Sauts, Chapitres & Piste Chapitre | 🟡 `0.5x–2x` (6 paliers), ±30s, tiroir chapitres | ❌ | ✅ **`0.5x–10x`** (pas 0.05/0.1) + **durées dynamiquement ajustées**, sauts configurables (`10s–5m`), **Mode Piste Chapitre**, barre 3 couches + encoches chapitres, prev chapitre >3s ⭐ | ❌ | ✅ **Contrôles complets ABS** |
| Sleep Timer | ✅ 15-60m + EoC + **fondu sonore (fade-out) 30s** ⭐ | ❌ | ✅ 5m-2h + libre + EoC + **ajustement live `±5m/±30m`** ⭐ | ❌ | ✅ **Fusion des deux** : presets + libre + EoC + ajustement live + **fade-out 30s** |
| Bookmarks audio, Queue & Chromecast | ✅ Bookmarks audio (`positionMs`+`trackIndex`+couleur+note) + MediaSession | ❌ | ✅ Bookmarks + **File d'attente + Auto-Play** + **Chromecast (fond 40 couvertures + bascule à chaud)** + MediaSession avec `chapterInfo` ⭐ | ❌ | ✅ Bookmarks unifiés Notebook + Queue persistant + Chromecast + MediaSession `chapterInfo` |

---

## Domaine 11 — Gestion Podcasts

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Recherche & Abonnement | ❌ | ❌ | ✅ **iTunes Search (31 régions)** + ajout direct URL RSS (Podcasting 2.0 & Podlove chapters, anti-SSRF) ⭐ | ❌ | ✅ **Module Podcast complet (modèle Audiobookshelf)** |
| Import / Export OPML | ❌ | ❌ | ✅ Import avec prévisualisation/sélection + Export OPML 1.0 ⭐ | ❌ | ✅ Import & Export OPML |
| Téléchargement auto & Rétention | ❌ | ❌ | ✅ **Cron mutualisé**, `maxNewEpisodesToDownload`, rétention glissante `maxEpisodesToKeep`, **circuit-breaker anti-flux morts** (`MAX_FAILED_EPISODE_CHECKS`) ⭐ | ❌ | ✅ Cron mutualisé + politiques de rétention + circuit-breaker |
| File téléchargement & Tagging | ❌ | ❌ | ✅ File sérialisée temps réel + **pipe `ffmpeg -c:a copy` auto-tagging** (avec repli brut) + gestion épisodes dispos vs téléchargés + **Quick Match Fuse.js** épisodes locaux + actions batch ⭐ | ❌ | ✅ Pipeline complet ABS + lecteur audio unifié + playlists mixtes |

---

## Domaine 12 — Suivi Lecture/Écoute, Notebook, Statistiques & Social

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Statuts de lecture | ✅ **9 statuts** (`UNREAD`, `READING`, `RE_READING`, `READ`, `PARTIALLY_READ`, `PAUSED`, `WONT_READ`, `ABANDONED`, `UNSET`) ⭐ | ❌ | 🟡 3 états + **seuils fin auto (secondes ou %)** + **masquer de Continue Listening/Series** ⭐ | 🟡 3 états (`UNREAD`, `IN_PROGRESS`, `FINISHED`) + **Archivé** (`ArchivedBook`) | ✅ **9 statuts Grimmory** + **Archivé** (CWA) + **Seuils auto-fin & masquage Continue** (ABS) |
| Notes personnelles & Notebook | ✅ Note personnelle + **Notebook unifié** (Surlignages + Notes + Signets) filtrable & **export Markdown** ⭐ | ❌ | 🟡 Bookmarks audio uniquement | 🟡 Note sur livre (globale Calibre) | ✅ **Note personnelle par user** + **Notebook unifié multi-formats** + export Markdown/JSON |
| Sessions de lecture & d'écoute | ✅ `reading_sessions` (ebook + PDF + comic + audio) ⭐ | ❌ | ✅ `playbackSessions` (appareil, OS, lecteur, `PlayMethod`, snapshot métadonnées, admin monitor) ⭐ | 🟡 Durée de session web déduite de `LOGIN` | ✅ Table unifiée `consumption_sessions` (tous médias, device, playMethod, snapshot métadonnées) |
| Statistiques Utilisateur & Bibliothèque | ✅ **18 graphiques Lecture** (incl. **Radars 8 axes Reading DNA & Habits**, Drop-Off, Horloge 24h, Sankey) + **6 stats Biblio** + **11 endpoints Écoute** ⭐ | ✅ Croissance 24 mois, taille disque, séries presque complètes, **Year-in-Review** | ✅ Streaks, **Heatmap 52 sem**, Top genres/auteurs, **Year-in-Review PNG 800×800 (3 variantes + Web Share API)** ⭐ | ✅ **4 onglets Deep Stats** : Heatmap horaire, vélocité, **Search Success Rate**, flux Sankey conversions, monitoring `LOGIN_FAILED`, **export CSV** ⭐ | ✅ **Centre Analytique Unifié** : Reading/Listening DNA + Heatmaps + Streaks + Biblio/Stockage + Pipelines + **Year-in-Review PNG partageable** + Export CSV + **Objectifs annuels** (manquant dans les 4 !) |
| Social & Journal externe | 🟡 Étagères publiques + **Hardcover sync progression** | ❌ | 🟡 Partages publics `/share/:slug` | 🟡 Étagères publiques + **Hardcover sync progression ET annotations Kobo → Reading Journal** ⭐ | ✅ Étagères publiques + Partages `/share/:slug` + **Hardcover Sync complet (progression + annotations → journal)** |

---

## Domaine 13 — Synchronisation Liseuses, Protocoles & Écosystème Externe

| Protocole / Intégration | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| **Kobo Sync API** | ✅ Complet : snapshots, **proxy Kobo Store**, KEPUB + **CBX→EPUB→KEPUB**, **`KoboSpanMap`**, auto-shelf, **sync notes 1–5 étoiles** ⭐ | ❌ | ❌ | ✅ Complet : **mode 100% offline/add-device**, **suppression 2-voies sur retrait étagère/Magic Shelf**, **cache-busting `mtime`**, **annotations Kobo → Hardcover** ⭐ | ✅ **Super-set Kobo Sync** combinant TOUS les atouts Grimmory + CWA |
| **KOReader Sync (KOSync)** | ✅ Natif (`/api/koreader/...`) + **convertisseur bidirectionnel EPUB CFI ↔ KOReader XPointer** ⭐ | ❌ | 🔌 Sidecar externe | ✅ Adapté (`/kosync` + Basic Auth + **plugin Lua `cwasync.koplugin`** + **historique illimité `partialMD5` LuaJIT quirk**) ⭐ | ✅ **KOSync natif** (auth standard MD5 + option Basic Auth) + **historique illimité `partialMD5`** + **pont CFI ↔ XPointer ↔ KoboSpanMap ↔ Hardcover** |
| **OPDS 1.2 + OpenSearch** | ✅ Comptes dédiés + 9 tris par compte + **Magic Shelves & Surprise** ⭐ | ✅ `/opds/` + OpenSearch (bloqué aux `requester`) | 🔌 Sidecar externe | ✅ Complet (index alphabétiques, **Magic Shelves**, exposition granulaire par étagère, **menu racine custom par user**, Calibre Companion `/ajax/book/<uuid>`) ⭐ | ✅ **OPDS 1.2 (et 2.0)** avec comptes dédiés, tris, Magic Shelves, exposition granulaire & menu personnalisable |
| **API Komga** (Comics/Mangas) | ✅ `/komga/api/v1/*` + **Clean Mode (`?clean`)** + stream pages CBX & PDF ⭐ | ❌ | ❌ | ❌ | ✅ **Adaptateur API Komga** (compatibilité Mihon/Tachiyomi/Komelia) |
| **Send-to-Kindle / Send-to-eReader** | ✅ Multi-SMTP (privés/partagés) + multi-destinataires + envoi 1 clic ⭐ | ❌ | ✅ SMTP admin + **self-service liseuses utilisateur** | ✅ SMTP + **Gmail OAuth2** + **auto-conversion préalable** + modale ad-hoc + sujet `"convert"` + **Auto-Send différé & routage sous-dossier user** ⭐ | ✅ Multi-SMTP/Gmail OAuth2 + self-service appareils + auto-conversion + Auto-Send différé & sous-dossier |
| **Open RSS Feeds (Podcasting 2.0)** | ❌ | ❌ | ✅ Pour Audiobook, Podcast, Série, Collection (+ Playlist), régénération paresseuse ⭐ | ❌ | ✅ **Open RSS Feeds** (Audiobook, Podcast, Série, Collection, Playlist, Étagère) |
| **Partages Publics `/share/:slug`** | ❌ | ❌ | ✅ Lecteur autonome (couleur couverture, `?t=`, cookie 30j, expiration, downloadable) ⭐ | ❌ | ✅ **Liens de partage publics** (audio + ebook/download + mot de passe optionnel + expiration) |
| **API Mobile & Apps Compagnons** | ✅ `/api/v1/app/*` (8 contrôleurs légers + OIDC mobile) | ✅ `/api/v1/library/export` (keyset) + `/api/queue` (*arr) | ✅ API REST + Socket.IO (app officielle iOS/Android + 26+ apps tierces) ⭐ | 🔌 Calibre-Web Companion (Flutter) | ✅ **API BFF/Mobile Yolk + Adaptateur REST compatible ABS sous `/abs`** (Plappa, ShelfPlayer, Lissen, CarPlay/Android Auto — sans Socket.IO, ADR-02) + `/api/queue` (*arr) |
| **Hardcover.app Sync** | ✅ Progression (Web, Kobo, KOReader) | ✅ Metadata + Séries + Import Lists | 🔌 Sidecar ShelfBridge | ✅ Progression + **Annotations Kobo → Journal** + **Auto-Fetch IDs + Review Queue** + Blacklist par livre ⭐ | ✅ **Intégration Hardcover totale** (Metadata, Éditions, Séries, Import Lists, Auto-Fetch IDs, Sync Progression & Annotations, Blacklist) |
| **Bridges Externes** | ❌ | ✅ Calibre (`calibredb` + **Bridge Push & Pull**), ABS scan, Grimmory BookDrop, BookOrbit, Prowlarr ⭐ | ❌ | ✅ Google Drive sync | ✅ Prowlarr + Webhooks sortants + Export/Drop folders (les ponts vers ABS/Grimmory/CWA deviennent superflus en mode tout-en-un mais restables en mode hybride) |

---

## Domaine 14 — Utilisateurs, Authentification, Permissions & Sécurité

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Modes d'authentification | Local (BCrypt + JWT 2h + Refresh DB), **OIDC complet**, Forward Auth | **4 modes (`enabled`, `local-only`, `proxy` fail-closed, `disabled`)**, **Argon2id**, Cookies HMAC v4, OIDC PKCE, API Key ⭐ | Local (bcrypt + JWT 1h + Refresh **grace 10m**), **OIDC PKCE Web+Mobile**, API Keys JWT | Local (politique mdp, auto-inscription domaines), **Guest**, **Magic Link + QR Code liseuse**, **LDAP/AD (auto-create)**, OAuth2/Generic OIDC, Reverse Proxy (auto-create) ⭐ | ✅ **Local (Argon2id + anti-OOM + anti-timing) + OIDC PKCE (Web & Mobile) + Forward Auth fail-closed + Guest (opt-in) + Magic Link/QR Code liseuse + API Keys + Sessions révocables** *(sans LDAP ni Google Drive — ADR-09)* |
| OIDC Avancé | ✅ PKCE, Group Mapping (admin/perms/biblios), Force-Only + coupe-circuit env, **Back-Channel Logout + WS `SESSION_REVOKED`**, **Diagnostic Tester** ⭐ | ✅ PKCE, env secrets, auto-recovery au boot, admin group, SSO-only | ✅ PKCE Web+Mobile, Auto-populate, **`authOpenIDAdvancedPermsClaim` (JSON perms granulaires)**, RP-Initiated Logout ⭐ | ✅ Auto-discovery, mappers JWT, admin group avec **anti-lockout** | ✅ **Super-set OIDC** : PKCE Web+Mobile, Auto-discovery, Diagnostic Tester, Group & Advanced Claims Mapping, Anti-lockout, Back-Channel Logout + révocation instantanée |
| Matrice de Permissions | ✅ **27 permissions booléennes granulaires** ⭐ | 🟡 3 rôles (`admin`, `user`, `requester` à allowlist fermée + double rate-limiter) ⭐ | 🟡 4 types (`root`, `admin`, `user`, `guest`) + 11 droits | 🟡 Bitmask 9 rôles + 19 drapeaux visibilité sidebar | ✅ **RBAC à profils préconfigurés (`root`/`admin`/`user`/`requester`/`guest`) + permissions granulaires (~30 droits) + allowlist stricte `requester`** |
| Restrictions de Contenu | ✅ **5 types** (Catégorie, Tag, Mood, ContentRating, AgeRating) × **`EXCLUDE`/`ALLOW_ONLY`**, appliqué partout (Web/OPDS/Komga) ⭐ | 🟡 Tenancy opt-in (`BINDERY_ENFORCE_TENANCY`) | ✅ Biblios + Tags (`Allowlist`/`Denylist`) + `accessExplicitContent` | ✅ Tags & Custom Column (`allow`/`deny`) + langue défaut | ✅ **Moteur de restrictions complet** (Bibliothèques, Catégories, Tags, Moods, Explicit, AgeRating, Custom Fields × `ALLOW`/`DENY`) appliqué sur 100 % des canaux |
| Défenses Sécurité & Audit | ✅ **SSRF natif Spring Boot 4 (29 CIDR)**, Rate-limit IP+User, **Audit Log 48 actions + GeoIP**, XML anti-XXE ⭐ | ✅ **SSRF 4 politiques (incl. Podman `pasta`)**, **Rédaction cryptographique secrets**, CSRF double-submit, Anti-DNS-rebinding, `HashOrDummy`, **Suppression user `reassign`/`purge`** ⭐ | ✅ `ssrf-req-filter` + whitelist, `sanitizeHtml`, Rate-limit auth, CORS mobile | ✅ CSRF, Flask-Limiter, loopback+token 256b interne, monitoring `LOGIN_FAILED` | ✅ **Défense en profondeur combinée** : SSRF 4 niveaux Spring Boot 4, Rédaction secrets, Argon2id sémaphore + anti-timing, CSRF BFF, Rate-limit, Suppression user `reassign`/`purge`, **Audit Log complet + GeoIP opt-in** |

---

## Domaine 15 — Tâches de Fond, Temps Réel & Notifications

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Moteur de Tâches & Cron | ✅ 7 tâches + **Cron 6-champs éditable en DB** + annulation + historique persistant (`tasks`) ⭐ | ✅ **18 jobs `SkipIfStillRunning`** exposés santé/Prometheus ⭐ | ✅ Cron mutualisés + `TaskManager` queue temps réel | ✅ APScheduler + Worker + **persistance & réhydratation `cwa_scheduled_jobs`** + annulation sur suppression livre ⭐ | ✅ **Scheduler unifié persistant en SQLite** (`SkipIfStillRunning`, crons éditables en UI, réhydratation post-reboot, annulation temps réel, historique + progression %) |
| Temps réel Client | ✅ WebSocket **STOMP** (12 queues/topics ciblés par user ou **par permissions**) ⭐ | 🟡 Polling léger (read-pool dédié) | ✅ **Socket.IO** (progression audio, scans, logs, tâches, présence en ligne) ⭐ | 🟡 Polling HTTP | ✅ **WebSocket (STOMP ou natif) / SSE** diffusant tâches, lectures multi-appareils, logs live, santé stockage, `SESSION_REVOKED` (+ pont Socket.IO si compat ABS retenue) |
| Canaux de Notifications Externes | ❌ (in-app uniquement) | ✅ **Webhook unifié + Outbox SQLite persistante** (retries, log UI, support natif **ntfy & Apprise**, **anti-mention Discord/Slack**, revalidation SSRF) ⭐ | ✅ **Apprise API** (6 événements, templates `{{var}}`, auto-désactivation après 5 échecs) ⭐ | ❌ (in-app uniquement) | ✅ **Moteur de notifications à Outbox SQLite persistante** : Webhooks HTTP, **ntfy**, **Apprise** (Discord/Telegram/Gotify/Slack/Pushover/...), Email, templates `{{var}}`, anti-mention, couvrant **tous les événements** (acquisition, import, podcast, backup, santé, requêtes, sécurité) |

---

## Domaine 16 — Administration, Sauvegardes & Observabilité

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Configuration centralisée | ✅ 28 `AppSettings` + 21 `UserSettings` | ✅ **Registre centralisé typé** + **Recherche instantanée dans les Settings** + Auto-save ⭐ | ✅ 12 sections `/config` | ✅ Panneau CW + 60+ `cwa_settings` + bouton Reset | ✅ **Registre typé centralisé** (secrets write-only) + **Recherche globale dans Settings** + portée Globale / Biblio / Utilisateur |
| Sauvegardes & Restauration DB | ❌ | ✅ **`VACUUM INTO` sur connexion RO dédiée** + cron + rétention + **Restauration à froid `.restore-pending` avec double `integrity_check`** ⭐ | ✅ Backup ZIP SQLite + couvertures (`db.backup()`) + upload + **restauration à chaud** ⭐ | ✅ Backup fichiers traités + Auto-Zip quotidien + outil "Last Resort" | ✅ **Backup en ligne `VACUUM INTO` (+ archive ZIP optionnelle des couvertures/configs)** + cron/rétention + **Restauration atomique `.restore-pending` vérifiée** |
| Journaux & Observabilité | ✅ Audit Log 48 actions, slow query >500ms, **OpenAPI Scalar**, Actuator, Healthcheck, Version GitHub | ✅ **Double pipeline Logs (ring 1000 + SQLite)** + **bascule `DEBUG` à chaud en UI** + **Santé 6 sources (timeouts indépendants)** + **Prometheus/Grafana** ⭐ | ✅ Logs quotidiens + logs par scan + **console logs temps réel UI (7 niveaux)** + purge caches sélective ⭐ | ✅ Logs UI + archives conversions + `/health/live` & `/health` + watchdog deadlock | ✅ **Console logs temps réel UI + bascule `DEBUG` à chaud** + logs par scan/job + **Santé système multi-sources** + **Prometheus/Actuator** + **OpenAPI Scalar** + purge caches |

---

## Domaine 17 — UI/UX, Thématisation, i18n & Accessibilité

| Capacité | Grimmory | Bindery | Audiobookshelf | Calibre-Web Automated | Cible Yolk |
|---|---|---|---|---|---|
| Thèmes & Personnalisation | ✅ **13 thèmes + 17 accents + Clair/Sombre/Système/OLED**, sync thème cross-device, **Favicon SVG dynamique**, **Icônes Lucide + SVG custom** ⭐ | ✅ Clair/Sombre anti-FOUC + 4 accents **vérifiés WCAG en CI** ⭐ | ✅ Sombre contraste élevé + mode étagère bois/moderne + slider couvertures | 🟡 Sombre `caliBlur` forcé (clair désactivé), avatars, **mode léger auto e-ink** ⭐ | ✅ Clair / Sombre / OLED / Système + palettes d'accent WCAG + anti-FOUC + sync cross-device + icônes custom + **mode léger e-ink** |
| Internationalisation (i18n) | ✅ 23 langues (Transloco + Crowdin) | ✅ 10 langues (**lazy-loaded chunks**) ⭐ | ✅ 33 langues actives (43 fichiers) | ✅ 28 langues (Babel) | ✅ **Vue I18n** avec chunks lazy-loaded, détection navigateur + profil user (`en`, `fr` dès J1, extensible Crowdin) |
| PWA, Mobile & Onboarding | ✅ PWA Service Worker + manifeste, topbar mobile | ✅ PWA + **Checklist d'onboarding guidée** + **Toast "What's New"** ⭐ | ✅ PWA manifeste, mobile toolbar | 🟡 Responsive mobile + Add to Home Screen | ✅ PWA installable + Responsive Mobile-First + **Wizard/Checklist d'onboarding** + Toast "What's New" |
| Accessibilité & Raccourcis | ✅ **Police Atkinson Hyperlegible**, ARIA, **Command Palette**, raccourcis lecteurs + aide `?` ⭐ | ✅ Tests CI contraste & layout-shift, descriptions tactiles (pas de `title` seul) ⭐ | ✅ Raccourcis audio/lecteur hiérarchisés + ARIA | 🟡 ARIA de base + raccourcis comics/PDF | ✅ **WCAG AA vérifié**, **Atkinson Hyperlegible**, **Command Palette**, raccourcis clavier unifiés + aide `?` |

---

## Domaine 18 — Synthèse des « Pépites » Code Source Retenues pour Yolk

Au-delà des grandes fonctionnalités documentées, l'audit direct du code source des 4 projets a mis au jour **18 mécanismes d'ingénierie à très haute valeur ajoutée** que Yolk doit intégrer dès sa conception :

1. **Pont de position exact inter-liseuses (`KoboSpanMap ↔ EPUB CFI ↔ KOReader XPointer`)** *(Grimmory)* + **Historique illimité des checksums partiels MD5 (quirk LuaJIT)** *(CWA)* → assure une synchronisation sans faille entre Web, Kobo et KOReader même après édition ou polissage d'un fichier.
2. **Streaming EPUB ressource par ressource** *(Grimmory)* → élimine le téléchargement intégral d'EPUB lourds dans Foliate.js.
3. **Architecture SQLite Double Pool (1 Writer `BEGIN IMMEDIATE` + N Readers `query_only`) + `VACUUM INTO` sur connexion RO + Restauration `.restore-pending`** *(Bindery + ABS)* → supprime les blocages `SQLITE_BUSY` et les corruptions WAL sur restauration.
4. **Garde-fou Hardlink (`nlink > 1`) avant toute écriture métadonnées in-place** *(synthèse Bindery × Grimmory/CWA)* → concilie le seeding BitTorrent (hardlinks immuables) et le polissage/embedding métadonnées via copie-sur-écriture (CoW) automatique ou exclusion par bibliothèque.
5. **Docteur de Chemins en 8 étapes + Sonde de hardlink réelle** *(Bindery)* → élimine 90 % des erreurs de configuration Docker/NAS des utilisateurs *arr.
6. **Pair Gating (`importHeld` + timeout 72h)** *(Bindery)* → coordination automatique des paires Ebook + Audiobook (ex. pour Storyteller ou lecture/écoute synchrone).
7. **Superposition simultanée Lecteur Ebook + Lecteur Audio** *(Audiobookshelf)* → lire l'ebook tout en écoutant l'audiobook sur la même interface.
8. **Audio Absorption en mode `BOOK_PER_FOLDER` + Double couverture indépendante livre/audio** *(Grimmory)* → gestion naturelle d'une œuvre ayant à la fois un ebook et un audiobook dans le même dossier.
9. **Parsing natif des chapitres OverDrive MediaMarkers XML + Éditeur de chapitres avec recalibrage live en 1 clic** *(Audiobookshelf)*.
10. **Élimination complète du binaire `tone` au profit d'un pipeline 100 % `ffmpeg`** *(Audiobookshelf v2.39)* → simplifie l'image Docker.
11. **Magic Shelves à règles composites d'intégrité de séries (`seriesGaps`, `seriesPosition: next_unread`, `metadataPresence`)** *(Grimmory)* exposées dans **Kobo, OPDS, Komga et Dashboard** *(CWA + Grimmory)*.
12. **Connexion distante par Magic Link & QR Code + Mode léger e-ink** *(Calibre-Web)* → confort imbattable sur navigateurs de liseuses.
13. **Routage Auto-Send par sous-dossier utilisateur (`/ingest/<username>/`)** *(CWA)* + **Self-service appareils liseuses** *(ABS/Grimmory)*.
14. **Outbox persistante SQLite de notifications avec assainissement anti-mentions & compatibilité native ntfy/Apprise** *(Bindery)*.
15. **Protection SSRF multi-niveaux (`InetAddressFilter` Spring Boot 4 + mode Podman `pasta`) + Rédaction cryptographique déterministe des secrets** *(Grimmory + Bindery)*.
16. **Sémaphore anti-OOM sur Argon2id + Égalisation de timing `HashOrDummy` + Grâce de 10 min sur rotation de Refresh Token** *(Bindery + ABS)*.
17. **Tracking de déplacements fichiers par double clé (Inode + `FileFingerprint` dans `PendingDeletionPool`)** *(ABS + Grimmory)* → préserve métadonnées, étagères et progression lors d'un réarrangement disque externe.
18. **Bascule dynamique du niveau de log `DEBUG` à chaud en UI + Snapshot `Year-in-Review` PNG 800×800 partageable + Reading DNA** *(Bindery + ABS + Grimmory)*.
