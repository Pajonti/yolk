# 02 — Spécification Fonctionnelle Détaillée de Yolk (`MOD-01` à `MOD-16`)

> Ce document constitue le **cahier des charges fonctionnel unifié** pour la fabrication de **Yolk**. Il consolide et harmonise l'ensemble des fonctionnalités identifiées dans l'analyse de **Grimmory**, **Bindery**, **Audiobookshelf** et **Calibre-Web Automated** en 16 modules cohérents, sans redondance et avec des règles métier explicites pour les interactions entre modules (notamment entre acquisition *arr, hardlinks, écriture de métadonnées, lecture et synchronisation liseuses).
>
> **Conventions de priorité d'implémentation** :
> - **[P0 — Socle MVP]** : Indispensable dès la première version utilisable.
> - **[P1 — Cœur V1]** : Nécessaire pour atteindre la parité fonctionnelle majeure des 4 apps.
> - **[P2 — Parité Avancée & Finitions]** : Enrichissements avancés, intégrations spécialisées et confort power-user.

---

## MOD-01 — Bibliothèques, Catalogue Unifié & Modèle Multi-Formats

### Objectif
Unifier sous un seul catalogue cohérent les **livres numériques (ebooks)**, **bandes dessinées/mangas/comics**, **documents PDF**, **livres audio (audiobooks)**, **livres physiques** et **podcasts**, tout en préservant l'indépendance entre une *œuvre logique*, ses *éditions* et ses *fichiers physiques*.

### Exigences détaillées
- **`REQ-01-01` [P0] Multi-bibliothèques typées & multi-racines**
  - Une instance Yolk gère un nombre illimité de bibliothèques, chacune typée : `BOOK` (ebooks + PDF + audiobooks + physiques), `COMIC` (CBZ/CBR/CB7/CBT/PDF), `AUDIOBOOK` (audio uniquement ou audio prioritaire), `PODCAST`, ou `MIXED`.
  - Chaque bibliothèque associe **1 à N répertoires racines** (`library_roots`) sélectionnables via un explorateur de dossiers serveur confiné.
  - Paramètres propres à chaque bibliothèque :
    - Nom, icône (Lucide ou SVG personnalisé), ordre d'affichage, ratio de couverture (`1:1.6` livre vs `1:1` carré audio).
    - **Mode d'organisation** (fixé à la création) : `BOOK_PER_FILE` (1 fichier = 1 œuvre, sauf dossiers audio multi-pistes) ou `BOOK_PER_FOLDER` (tous les fichiers d'un sous-dossier = 1 œuvre multi-formats, avec **Audio Absorption** automatique d'un sous-dossier `audiobook/`).
    - **Formats autorisés** (`allowed_formats`) et **ordre de priorité des formats** (`format_priority`, ex. `KEPUB > EPUB > AZW3 > MOBI > PDF` et `M4B > OPUS > MP3 > FLAC`).
    - **Politique de stockage/modification disque** : `READ_ONLY` (aucune écriture/déplacement), `SAFE_COPY_ON_WRITE` (défaut : vérifie `nlink > 1` avant toute écriture in-place pour ne jamais corrompre un hardlink torrent), ou `IN_PLACE`.
    - **Précédence des sources de métadonnées locales** (ordre configurable glisser-déposer : `sidecar_json`, `opf_file`, `embedded_tags`, `nfo_file`, `txt_files`, `folder_structure`).
    - Surveillance temps réel (`watch_enabled`), cron d'auto-scan (`auto_scan_cron`), template de nommage dédié, grille de providers métadonnées dédiée, option `audiobooks_only`, seuils d'auto-complétion lecture/écoute (`mark_finished_percent`, `mark_finished_remaining_seconds`), contrôle `epubs_allow_scripted_content`.

- **`REQ-01-02` [P0] Hiérarchie `Work` → `Edition` (1:N) + `MediaFile` (1:N) & Dual-Slot**
  - Une œuvre (`Work`) peut posséder :
    - **0 fichier** : livre physique (`is_physical = true`, badge `PHY`) ou œuvre suivie/voulue (`acquisition_status = WANTED`).
    - **Slot Ebook / Document / Comic** : un fichier principal (selon `format_priority`), des formats alternatifs (`role = ALTERNATIVE`, ex. EPUB + PDF + KEPUB) et des fichiers supplémentaires (`role = SUPPLEMENTARY`, ex. carte PDF bonus).
    - **Slot Audiobook** : un fichier unique (`M4B`, `MP3`, `OPUS`, etc.) ou un dossier multi-pistes/multi-disques (`is_folder_based = true`, pistes ordonnées avec numéros disque/piste et chapitres).
  - Un même `Work` peut simultanément remplir les deux slots (`media_mode = BOTH`) avec **double couverture indépendante** (couverture livre verticale + couverture audiobook carrée) et **verrous séparés**.
  - Chaque `Work` peut référencer **1 à N `Edition`** (éditeur, date, ISBN-10/13, ASIN, langue, format, pages, narrateur, durée, couverture, `is_primary`) pour gérer finement le matching multi-sources et l'acquisition.

- **`REQ-01-03` [P1] Catalogue de livres physiques & Import ISBN en masse**
  - Création manuelle d'un livre physique (`is_physical = true`) sans fichier disque.
  - Import en masse depuis liste collée ou fichiers `.txt`/`.csv`/`.tsv` (compatible scanneur de code-barres), avec validation ISBN-10/13, déduplication, enrichissement séquentiel temps réel et bouton d'annulation.

- **`REQ-01-04` [P1] Extension Métadonnées Comics/Mangas**
  - Fiche dédiée `ComicMetadata` rattachée à `Work` : `issue_number`, `volume_name`, `volume_number`, `story_arc`, `story_arc_number`, `alternate_series`, `alternate_issue`, `imprint`, `comic_format`, `black_and_white`, `is_manga`, `reading_direction` (`LTR`/`RTL`), `web_link`, `notes`.
  - Relations typées : **Personnages**, **Équipes**, **Lieux**, et **Créateurs par rôle** (`WRITER`, `PENCILLER`, `INKER`, `COLORIST`, `LETTERER`, `COVER_ARTIST`, `EDITOR`).

- **`REQ-01-05` [P1] Gestion des éléments manquants, invalides & corbeille logique**
  - Un fichier disparu du disque passe en `is_missing = true` (jamais détruit immédiatement afin de préserver progression, notes et étagères), regroupé dans une vue *Problèmes / Issues* avec purge ou réconciliation manuelle.
  - Soft-delete (`deleted_at`) avec purge différée configurable (défaut 7 jours) ou suppression définitive immédiate (option DB uniquement vs DB + disque).

---

## MOD-02 — Ingestion, Surveillance Disque, Sas Yolk Drop & Migrations

### Objectif
Offrir un système d'entrée universel qui s'adapte à la fois au confort « zéro friction » (CWA Auto-Ingest), au contrôle qualité méticuleux (Grimmory BookDrop) et à l'adoption/migration de bibliothèques existantes (Bindery).

### Exigences détaillées
- **`REQ-02-01` [P0] Surveillance disque hybride (Local, NAS, Docker Desktop/WSL2 & Webhook)**
  - Surveillance temps réel sur les bibliothèques (`watch_enabled = true`) via `java.nio.file.WatchService` en stockage local, avec **bascule automatique ou explicite en mode Polling** (intervalle configurable, défaut 5s) si montage réseau (`YOLK_STORAGE_MODE=NETWORK` ou détection Docker Desktop/WSL2/NFS/SMB).
  - **Stabilisation anti-fichiers incomplets** : ignore les extensions temporaires (`*.part`, `*.crdownload`, `*.download`, `*.uploading`, `*.temp`), vérifie la stabilité `size`/`mtimeMs` sur 2 lectures (jusqu'à timeout configurable) et applique un debounce sur les dossiers en cours de copie (indispensable pour dossiers audiobooks multi-pistes).
  - **Suivi intelligent des déplacements/renommages** : double réconciliation par **Inode (`ino`)** ET par **`PendingDeletionPool` + `FileFingerprint` (partialMD5)** afin qu'un fichier déplacé ou renommé hors de Yolk conserve son identité, ses métadonnées, ses étagères et la progression de tous les utilisateurs.
  - **Webhook Watcher externe** (`POST /api/v1/watcher/notify`) pour permettre aux scripts NAS/Synology/TrueNAS de notifier chirurgicalement un ajout/suppression/renommage sans rescan complet.
  - Respect du fichier `.yolkignore` (et `.binderyignore`) + exclusion automatique des dossiers systèmes (`@eaDir`, `.stversions`, `.zfs`, `#recycle`, `.Trash*`, `.DS_Store`, `Thumbs.db`) et des dossiers de téléchargement clients.

- **`REQ-02-02` [P0] Scanner incrémental, Smart Track Order & Parsing de structure**
  - Scan incrémental (saute les fichiers dont `ino`/`mtime`/`size` sont inchangés) vs *Force Rescan* annulable en direct, déclenchable par bibliothèque, par lot ou par item unique.
  - Extraction automatique depuis la structure de dossiers : `/Auteur/Série/Titre/`, `[ASIN]`, `{Narrateurs}`, `YYYY -` / `(YYYY)`, `Vol. X` / `Book X` / `0.5 -`, sous-titres après ` - `, et regroupement automatique multi-disques (`CD01`, `Disc 2`, `Part 1`).
  - **Smart Track Order** : trie intelligemment les pistes audio (disque + piste extraits des tags ou noms de fichiers nettoyés) avec réordonnancement et exclusion manuels persistants (`manually_verified`).
  - Les fichiers/dossiers présents sur disque mais non appariés (en mode *metadata-first* ou lors d'un import ambigu) sont collectés dans **`unmatched_units`** pour adoption assistée.

- **`REQ-02-03` [P0] Sas « Yolk Drop » (Fusion BookDrop + CWA Auto-Ingest)**
  - Un dossier surveillé dédié (`/ingest`, configurable) fonctionne selon **deux modes configurables** (globalement ou par règle) :
    1. **Mode Revue Interactive (style BookDrop)** : extrait métadonnées embarquées → lance optionnellement l'enrichissement en ligne → met en attente de revue UI (diff côte-à-côte original vs enrichi, édition unitaire ou par lot, **extracteur par pattern de nom de fichier avec regex protégée anti-ReDoS timeout 5s** et prévisualisation sur 5 fichiers) → finalisation vers la bibliothèque cible ou rejet.
    2. **Mode Auto-Ingest Direct (style CWA)** : détection → vérification stabilité → conversion auto optionnelle → EPUB Fixer optionnel → backup original optionnel → insertion bibliothèque (avec politique `ignore` / `overwrite` / `new_record`) → auto-metadata optionnel → **Auto-Send différé vers liseuse** (avec **routage par sous-dossier utilisateur `/ingest/<username>/`**) → calcul checksums KOReader → nettoyage source.
  - Rattrapage automatique au démarrage des fichiers déposés pendant un arrêt, file de retry persistante et archivage quotidien ZIP des backups d'ingest.

- **`REQ-02-04` [P0] Upload Web complet (Fichiers & Dossiers)**
  - Drag & Drop multi-fichiers **ET dossiers entiers (`webkitdirectory`)** depuis l'UI, avec regroupement automatique en cartes d'œuvres, pré-édition titre/auteur/série, Auto-Fetch optionnel avant placement, anti-collision (`409 Conflict` avec choix `overwrite`), écriture atomique (`*.uploading` → `rename`), et choix de routage : direct en bibliothèque ou via Yolk Drop.
  - Upload de **formats alternatifs**, de **fichiers supplémentaires** et **remplacement du binaire** d'un fichier existant (ex. sauvegarde PDF annoté).

- **`REQ-02-05` [P1] Adoption, Fix Match & Suite de Migrations Externes (avec Rollback)**
  - **Adoption UI** : vue dédiée aux `unmatched_units` avec facettes, suggestions automatiques (y compris indices de série depuis le chemin), adoption atomique avec bouton **Undo**, et ignore unitaire/masse.
  - **Import manuel depuis dossier serveur** (explorateur confiné à une liste blanche de 32 dossiers sources max) avec job asynchrone **"Match All"** et action **Fix Match / Reassign** sur fichiers déjà importés.
  - **Importateurs de migration** (tous asynchrones avec reprise sur point de contrôle, journal de provenance et **Rollback prévisualisable + exécutable** lorsque applicable) :
    1. **Calibre (`metadata.db` en lecture seule)** : livres, métadonnées, séries, tags, couvertures, colonnes personnalisées, formats, statuts.
    2. **Audiobookshelf** : import API multi-bibliothèques (livres + podcasts), progression utilisateurs, remapping chemins, file de résolution des conflits métadonnées.
    3. **Readarr (`readarr.db`)** : auteurs suivis, indexeurs, clients de téléchargement, blocklist.
    4. **Grimmory / BookLore** : import API ou export JSON (livres, étagères, progression, notes).
    5. **Goodreads CSV** : workflow 2 phases (prévisualisation + commit), filtrage par étagères, nettoyage format Excel `="ISBN"`, tolérance BOM UTF-8.
    6. **CSV d'auteurs** & **OPML Podcasts**.

---

## MOD-03 — Pipelines Fichiers, Conversions, Polissage, Outils Audio & Doublons

### Objectif
Couvrir 100 % des traitements de fichiers : lecture/écriture de métadonnées, réparations EPUB, conversions de formats, outillage audio FFmpeg, organisation sur disque et hygiène anti-doublons — sans jamais casser les hardlinks de seeding.

### Exigences détaillées
- **`REQ-03-01` [P0] Formats supportés & Détection par Magic Bytes**
  - **Ebooks (33 formats via moteur natif + Calibre CLI embarqué)** : `epub`, `kepub`, `mobi`, `azw`, `azw3`, `azw4`, `fb2`, `fbz`, `txt`, `txtz`, `rtf`, `lit`, `lrf`, `djvu`, `docx`, `odt`, `html`, `htmlz`, `chm`, `pdb`, `pml`, `rb`, `snb`, `tcr`, `prc`, `kfx`, `kfx-zip`, `acsm` (avec support plugins Calibre utilisateur dans `/config/calibre/plugins`).
  - **Comics / Documents** : `pdf`, `cbz`, `cbr`, `cb7`, `cbt`, `cbc`.
  - **Audio (20 extensions)** : `m4b`, `mp3`, `m4a`, `flac`, `opus`, `ogg`, `oga`, `mp4`, `aac`, `wma`, `aiff`, `aif`, `wav`, `webm`, `webma`, `mka`, `awb`, `caf`, `mpg`, `mpeg`.
  - **Détection réelle par Magic Bytes** (Apache Tika + sniff 512 octets) prioritaire sur l'extension (détecte un `.cbr` qui est en fait un ZIP, bloque les faux ebooks `< 4 KiB` ou stubs HTML).

- **`REQ-03-02` [P0] Extraction universelle de métadonnées & Empreintes**
  - Extracteurs natifs Java / `ffprobe` / `pdfium4j` :
    - **EPUB** (OPF 2/3, préfixes `calibre:*`, `calibre:user_metadata`, `belongs-to-collection`, `rendition:layout=pre-paginated`).
    - **MOBI / AZW / AZW3** (parseur binaire natif PalmDB/Record0/EXTH extrayant titre, auteur, ISBN, ASIN, langue et couverture).
    - **FB2** (XML FictionBook 2.0 + `<binary>` base64), **PDF** (`pdfium4j` XMP + rendu page 1), **CBX** (`ComicInfo.xml` complet + `ComicBookInfo` + tri naturel des images).
    - **Audio** (`ffprobe` + tags ID3/MP4/Vorbis/Audible/MusicBrainz + **parseur OverDrive MediaMarkers XML**).
    - **Fichiers annexes disque** : `metadata.json` (Yolk/Grimmory/ABS), `metadata.opf` (Calibre), `.nfo`, `desc.txt`, `reader.txt`.
  - **Calcul & historique illimité des empreintes** : calcul du **KOReader Partial MD5** (reproduisant exactement le débordement 32 bits LuaJIT) conservé dans une table historique `file_checksums` à chaque étape (ingestion, conversion, réparation, polissage, export) afin qu'une copie ancienne sur liseuse reste toujours synchronisable.

- **`REQ-03-03` [P1] Écriture métadonnées, Polissage, Sidecars & Garde-fou Hardlink**
  - **Garde-fou Hardlink critique** : avant toute modification d'un fichier sur disque, Yolk inspecte le compteur de liens physiques (`Files.getAttribute(path, "unix:nlink")`). Si `nlink > 1` (fichier partagé avec un client torrent en seeding) :
    - En mode `SAFE_COPY_ON_WRITE` : casse proprement le hardlink en créant une copie locale modifiée puis remplacement atomique (le torrent continue de seeder intact !).
    - En mode `READ_ONLY` : refuse l'écriture embarquée et utilise uniquement la BDD + fichiers sidecar.
  - **Écriture embarquée activable par format** (avec sauvegarde `.bak` + rollback auto + seuil taille max) :
    - **EPUB & AZW3** : réécriture OPF + couverture + nettoyage artefacts (natif Java ou **`ebook-polish -c -o -U`** embarqué pour upgrade structurel EPUB2→EPUB3 et écriture AZW3).
    - **PDF** : écriture XMP via `pdfium4j`.
    - **CBX** : écriture `ComicInfo.xml` (avec conversion optionnelle CBR/CB7 → CBZ).
    - **Audio** : queue sérialisée **100 % `ffmpeg` (`FFMETADATA1`)** injectant tags, couverture (conversion WebP→MJPEG) et chapitres (prévisualisation complète des tags avant lancement + backup des pistes originales).
  - **Sidecars configurables** : export/import `metadata.json` (suivi 5 statuts `IN_SYNC`/`OUTDATED`/`MISSING`/`CONFLICT`/`NOT_APPLICABLE`) et/ou `metadata.opf` atomique.

- **`REQ-03-04` [P1] Moteur de Conversion Universel (Calibre CLI + Kepubify) & Kindle EPUB Fixer 2.0**
  - **Conversions natives rapides** :
    - `EPUB → KEPUB` via `kepubify` (batch ou à la volée Kobo, option `--hyphenate`).
    - `CBZ / CBR / CB7 → EPUB → KEPUB` (templates + compression JPEG configurable) pour liseuses Kobo.
    - `CBR / CB7 → CBZ`.
  - **Conversions universelles (33 formats via Calibre CLI `ebook-convert` embarqué par défaut — ADR-01)** :
    - Conversion unitaire manuelle depuis la fiche livre ou à la volée avant Send-to-Kindle / Kobo (ex. `MOBI/AZW3/FB2/DOCX → EPUB → KEPUB`).
    - **Auto-Convert à l'ingest** : format cible configurable (`epub`, `kepub`, `azw3`, `mobi`, `pdf`) + listes `ignored_formats` et `retained_formats`.
    - **Convert Library (masse)** : sélectionne la meilleure source selon une hiérarchie de formats, logs en streaming temps réel, annulation, planification différée persistante et backup des originaux.
    - Support des **plugins Calibre** montés par l'utilisateur dans `/config/calibre/plugins` (ex. `KFX Input`).
  - **Kindle EPUB Fixer 2.0 (implémenté en Java pur dans Yolk)** :
    - Exécutable auto à l'ingest, à l'unité, en masse ou à la volée pour le lecteur web.
    - Corrige : encodage vers UTF-8 (modes normal/agressif), liens `<body id>`, déclarations XML dupliquées dans `META-INF/container.xml`, normalisation `<dc:language>` conforme Amazon Send-to-Kindle, suppression des `<img>` sans `src`, et options avancées activables (`strip_embedded_fonts`, `remove_javascript`, validation images/CSS, `strip_amazon_identifiers`).

- **`REQ-03-05` [P1] Outils Audio Avancés (100 % FFmpeg)**
  - **Fusion / Encodeur M4B** : fusionne les pistes d'un audiobook multi-fichiers (ou ré-encode un fichier unique) en un `.m4b` unique avec couverture, tags `FFMETADATA1` et chapitres. Presets intelligents (`Copy` auto-sélectionné si pistes AAC homogènes, `AAC`, `OPUS`, bitrates `32k–192k`, mono/stéréo, mode avancé libre), progression piste par piste en temps réel, annulation et backup des pistes originales.
  - **Éditeur de Chapitres complet** :
    - Édition précise `HH:MM:SS` (>100h supporté) ou secondes, boutons `±1s`, décalage global (*Shift Times*).
    - **Pré-écoute audio inline** avec recalibrage du début de chapitre en 1 clic sur le chrono.
    - **Verrouillage de chapitres** individuel / par plage (`Shift+Clic`) / global.
    - **Générateur en masse par motif** (`Chapter 01` avec zéro-padding auto, 1 à 50 chapitres), génération depuis les pistes audio, et **Lookup Audnexus/Audible** (10 régions) avec option *Remove Audible Branding* et choix *Map Titles Only* vs *Apply All*.

- **`REQ-03-06` [P1] Organisation, Renommage Disque & Gestion des Couvertures**
  - **Templates de nommage unifiés** (séparés livre / dossier audiobook / piste audio) avec tokens (`{Author}`, `{SortAuthor}`, `{Title}`, `{Subtitle}`, `{Year}`, `{Series}`, `{SeriesNumber:2}`, `{Lang}`, `{Publisher}`, `{ISBN}`, `{ASIN}`, `{Narrator}`, `{Genre}`, `{Part}`, `{ext}`), modificateurs (`:first`, `:sort`, `:initial`, `:upper`, `:lower`), **blocs conditionnels `{ ({Year}) }` / `<{Series}|Standalone>`**, troncature UTF-8 byte-safe (214 octets/segment), noms réservés Windows, et mode **Reorganize Preview & Apply** (portée Livre / Auteur / Bibliothèque), avec désenregistrement temporaire du watcher, déplacement atomique et nettoyage des dossiers vides.
  - **Aplatissement multi-disques (`flatten_multi_disc`)** lors de l'import/organisation d'audiobooks.
  - **Couvertures** : double couverture (livre + audio), cache WebP/JPEG multi-résolutions (`OG`/`SM`/`MD`/`LG`), **mosaïques 4 couvertures pour les séries**, **Smart Cover Cropping** (évite les bandes unies des webtoons), **générateur procédural Java2D haute définition** (unitaire ou masse), upload / import URL anti-SSRF / extraction embarquée / recherche streaming (DuckDuckGo + AudiobookCovers).

- **`REQ-03-07` [P1] Détection Intelligente & Résolution des Doublons**
  - **Détection hybride à 5 signaux Union-Find** (ISBN-10/13, IDs externes, Titre+Auteur normalisés avec langue optionnelle, Même dossier, Nom de fichier) adossée à un **index persistant incrémental** (`criteria_fingerprint`, debounce post-ingest, cron configurable).
  - **6 stratégies de résolution manuelle ou automatique** : `newest`, `oldest`, `merge` (fusionne tous les formats manquants dans le gagnant), `highest_quality_format` (table de scores JSON personnalisable), `most_metadata`, `largest_file_size`.
  - **Sécurité** : prévisualisation *dry-run*, backup automatique des doublons supprimés, vérification d'espace disque libre, annulation des tâches en attente liées aux livres supprimés, masquage par utilisateur (`dismissed_groups`), journal d'audit, et actions unitaires **Attach File** (fusionner 2 livres comme formats alternatifs) et **Detach File** (séparer un format en livre distinct).

---

## MOD-04 — Acquisition, Veille & Automatisation (*arr & Requêtes)

> **Modularité** : Ce module entier peut être activé ou masqué par un interrupteur global (`acquisition.enabled`, ainsi que `auto_grab.enabled` pour la veille seule sans téléchargement automatique) afin que les utilisateurs souhaitant uniquement une bibliothèque de lecture/écoute aient une interface épurée.

### Exigences détaillées
- **`REQ-04-01` [P1] Veille d'Auteurs, de Séries & Calendrier de Sorties**
  - Drapeau maître `author.monitored` + 5 modes de veille : `all`, `future`, `latest` (`N` derniers), `none`, `series` (séries cochées).
  - Drapeau `work.excluded` indépendant de `work.monitored` (écarte un coffret/résumé sans le supprimer).
  - Tâche **Découverte d'auteurs** (`author-discovery`, cadence 24h–720h) émettant la notification `bookAnnounced`.
  - **Monitoring de séries** (`upcoming` vs `all`), pose de **`book_search_holds`** jusqu'à la date de sortie pour éviter les grabs prématurés, liaison & diff de série Hardcover + action **Combler la série en 1 clic**.
  - **Listes d'import externes** (ex. listes Hardcover synchronisées toutes les 1h–168h avec exclusions).
  - **Vue Calendrier (`/calendar`)** des sorties passées et à venir des auteurs/séries suivis.

- **`REQ-04-02` [P1] Indexeurs Newznab / Torznab & Synchronisation Prowlarr**
  - Support natif **Newznab** (Usenet) et **Torznab** (BitTorrent), plus **synchronisation Prowlarr** automatique (incluant les catégories étendues `100xxx` type MAM, propagation des limites de seed et garde-fou anti-effacement si Prowlarr retourne 0 résultat).
  - Contrôles par indexeur : catégories + `include_parent_categories`, priorité, `enable_rss`/`automatic`/`interactive`, **`freeleech_only`** (parking en `pending_releases`), **`daily_query_limit`** (fenêtre glissante 24h), **cooldown exponentiel** sur erreur/429 (1h → 3h → 6h → 12h → 24h), épinglage vers un `download_client_id`.
  - **Cascade de recherche à 4 niveaux** (parallèle, timeout 60s) : identifiants exacts (ISBN/ASIN) → variantes titre/auteur normalisées Unicode NFD & translittérées → pliage des nombres en toutes lettres & variantes volumes (`Vol.`, `Tome`, `#`) → passe spécifique aux articles élidés français/italiens (`L'`, `D'`).
  - **Détection automatique des flux pré-fabriqués (*canned feeds*)** qui renvoient les dernières sorties génériques quand rien ne correspond.

- **`REQ-04-03` [P1] Profils Qualité, Métadonnées, Délais & Moteur de Scoring**
  - **`QualityProfile`** : liste ordonnée des formats par type média, tailles min/max, **upgrades automatiques** (`upgrade_allowed`, `cutoff`, `remove_replaced` — supportés pour ebooks ET optionnellement audiobooks).
  - **`MetadataProfile`** : langues autorisées, popularité min, filtres (`skip_missing_date`, `skip_missing_isbn`, `skip_parts_and_sets`, `skip_series_secondary`).
  - **`DelayProfile`** : protocole préféré (Usenet vs Torrent), délais en minutes, `bypass_if_highest_quality`, parking dans `pending_releases`.
  - **Spécifications de rejet explicables** : bruit non-livre, pertinence titre/auteur/alias/titres frères, `reject_words` globaux, langue, `MultiBookPackSpec`, `DeadTorrentSpec` (0 seeder en auto), `EditionAllowed` (`prefer_unabridged`/`require_unabridged`), `PreferredNarrators`, `BlocklistedSpec`.
  - **Scoring composite transparent** : rang format, langue, `RETAIL`/`UNABRIDGED`/`ABRIDGED`, narrateur préféré, proximité année, popularité logarithmique bornée, densité audio **MiB/min**, correspondance exacte ISBN/ASIN, priorité indexeur.
  - **Recherche Interactive** : affiche les résultats acceptés **ET** une section dépliable des résultats **filtrés avec motifs détaillés**, tous téléchargeables manuellement, plus audit trail de debug (`/search/last-debug`).

- **`REQ-04-04` [P1] 7 Clients de Téléchargement & Docteur de Chemins**
  - Implémentation des 7 clients : **SABnzbd**, **NZBGet** (avec inspection `loadlog`/`sysinfo` anti-UnRAR manquant), **qBittorrent** (tags + seed limits), **Transmission** (suivi par info-hash), **Deluge** (plugin Label), **rTorrent** (HTTP XML-RPC + SCGI direct), et **`slskd >= 0.26.0` (Soulseek)** cantonné strictement à la recherche interactive et au grab manuel avec plafonds stricts (5000 fichiers recherche, 200 fichiers / 10 Go transfert, content-check forcé `block`).
  - Options par client : SSL, `url_base`, activation/catégories distinctes Ebook / Audiobook / Comic, `remove_on_import`, `path_remap`.
  - **Docteur de Chemins en 8 étapes** : teste connectivité, auth, visibilité du dossier, permissions et exécute une **sonde réelle de hardlink** entre dossier de téléchargement et racine bibliothèque + assistant `pathRemap`.

- **`REQ-04-05` [P1] Machine à États Téléchargements, Validation Post-Download & Blocklist**
  - **FSM strictement typée à 11 états** (`grabbed`, `downloading`, `completed`, `importPending`, `importing`, `imported`, `failed`, `importFailed`, `importBlocked`, `importExternal`, `importHeld`).
  - **Surveillance & Stalls** : poll clients toutes les 15s ; détection stalls toutes les 5m (seuil défaut 120m) distinguant échec client (blocklist + retry) vs magnet sans métadonnées (retry sans blocklist + garde-fou panne globale >50%).
  - **Validation post-téléchargement avant import** :
    1. Magic bytes (`formatsniff`) vs profil qualité.
    2. Contrôle langue (EPUB/Kindle `dc:language` ou vote majoritaire jusqu'à 50 pistes audio) ; bloque + blocklist `book` + re-recherche en cas d'écart ; corrige et journalise si langue autorisée différente du provider.
    3. **Content Check** (`off` / `warn` / `block`, durci sur `slskd` et upgrades) comparant titre/auteur embarqués, alias et titres frères.
    4. Filtrage artefacts (`.par2`, `.nfo`, `.sfv`, `.nzb`) + **extraction ZIP Usenet durcie** (sandbox `Path`, quotas 20 archives / 2000 entrées / 4 GiB / ratio 100x / 64 MiB libre / rollback).
  - **Modes de placement** : `auto` (hardlink torrent / move Usenet), `hardlink`, `copy`, `move`, `external` (Drop Folder avec **Pair Gating `importHeld`** + timeout 72h pour Storyteller).
  - **Blocklist scopée** (`book` vs `release` global) + bouton **Rejeter l'import en 1 clic** dans l'historique (supprime le fichier, blockliste la release et repasse en `WANTED`).

- **`REQ-04-06` [P1] Workflow de Requêtes Utilisateurs**
  - Demande d'un livre ou d'un auteur avec choix du format (`ebook`, `audiobook`, `both`) et de la **langue souhaitée**.
  - Plafond de requêtes en attente par utilisateur (défaut 25).
  - **Auto-approbation** globale + surcharge tri-state par utilisateur + quota quotidien UTC.
  - Gestion de l'**élargissement de format** sur un livre déjà présent en bibliothèque (ex. ajout du slot audiobook).
  - Support de délégation `forUser` via clé API pour portails tiers (Seerr, etc.).

---

## MOD-05 — Métadonnées & Enrichissement Externe Multi-Sources

### Exigences détaillées
- **`REQ-05-01` [P0] Catalogue unifié de Providers & Custom Providers OpenAPI**
  - Architecture d'agrégateur hot-swappable (reconfiguration à chaud sans redémarrage, avec rapport de dégradation `SafeToBind` et caches `singleflight`).
  - **Providers intégrés** :
    - *Généralistes* : OpenLibrary (180 req/m), Google Books (quota/clé opt.), Hardcover (GraphQL : livres, éditions, séries, moods, listes), Apple Books / iTunes.
    - *Audiobooks & Auteurs* : Audible (10 régions + matching pondéré durée audio), Audnexus (livres, auteurs, chapitres), AudiobookCovers.
    - *Nationaux & Spécialisés* : **BnF** (SRU/CQL, pacer 1 req/s — essentiel francophone), **DNB** (SRU/MARC21 + couvertures MVB), Nasjonalbiblioteket, **ComicVine** (personnages/équipes/lieux/créateurs), **RanobeDB** (Light Novels), **Wikidata/Wikimedia Commons** (strictement par ID d'autorité, attribution CC), Amazon (22 domaines opt-in), Goodreads (opt-in), Kobo Books (opt-in), Douban, LubimyCzytać, FantLab.
    - *Couvertures & Photos* : DuckDuckGo (SSE), AudiobookCovers (SSE).
  - **Custom Metadata Providers (Spec OpenAPI 3.0 compatible Audiobookshelf)** : permet de brancher tout serveur HTTP communautaire (`GET /search?query=&author=&isbn=&mediaType=` + header `Authorization`) dans Quick Match, Batch Match, Upload et Cover Search.

- **`REQ-05-02` [P0] Matrice de Priorités, Modes d'Application & Verrous**
  - **Matrice champ par champ** (45+ champs) : cascade `p1 → p2 → p3 → p4` + interrupteur par champ, avec **surcharges par bibliothèque** (ex. BnF/Hardcover pour Romans FR, Audible pour Audiobooks, ComicVine pour Comics, RanobeDB pour Light Novels).
  - **Modes** : `REPLACE_MISSING`, `REPLACE_ALL`, `REPLACE_WHEN_PROVIDED`, `SMART` (seuil confiance configurable ex. 0.85, ne remplace titre/description que si plus riche).
  - **File de révision avant application** : propose des diffs champ par champ (`MetadataFetchProposal` / `HardcoverMatchQueue`) validables ou rejetables unitairement ou en lot.
  - **Verrous granulaires (`locked_fields`)** sur `Work`, `Edition`, `ComicMetadata` et `Author`, verrouillables/déverrouillables en lot ou champ par champ.
  - **Recherche interactive SSE** diffusant les résultats multi-providers en direct, avec **explorateur d'éditions** (Hardcover/OpenLibrary) et sélection mémorisée des champs à appliquer.

- **`REQ-05-03` [P1] Score de Complétude, Avis Publics & Metadata Manager**
  - Score pondéré configurable de complétude métadonnées + filtre des champs manquants (15+ critères `missing`).
  - Téléchargement optionnel d'**avis publics** (Amazon, Goodreads, Douban) avec filtre spoiler et plafond configurable.
  - **Metadata Manager (`/metadata-manager`)** sur Auteurs, Narrateurs, Séries, Catégories, Tags, Moods, Éditeurs, Langues : **fusionner**, **renommer**, **séparer** une valeur combinée, **supprimer**, filtre **"Select Similar"**, **Relink d'auteur** entre providers (unitaire/lot), et propagation automatique aux fichiers/sidecars si configurée.

---

## MOD-06 — Organisation, Étagères, Magic Shelves, Playlists & Champs Custom

### Exigences détaillées
- **`REQ-06-01` [P0] Étagères Classiques (Shelves / Collections Unifiées)**
  - Étagères personnelles (privées) ou partagées (publiques, soumises à permission), avec icône Lucide/SVG, tri dédié **et réordonnancement manuel par glisser-déposer (`order`)**.
  - Drapeaux de synchronisation par étagère : `kobo_sync`, `opds_exposed`, et ouverture en **flux RSS public** (si contient des audiobooks).
  - Vue dédiée **"Livres non classés" (`/unshelved`)** et conversion en 1 clic d'une étagère audio en Playlist.

- **`REQ-06-02` [P1] Magic Shelves (Moteur de Règles Unifié)**
  - Constructeur visuel récursif (`AND` / `OR` imbriqués) avec aperçu temps réel, privées ou publiques, duplication, icône personnalisée.
  - **60+ champs filtrables** (fusion Grimmory + CWA + ABS + Bindery) : organisation (`library`, `shelf`, `isPhysical`), bibliographie complète, **séries composites** (`seriesStatus`, **`seriesGaps`**: `any_gap`/`missing_first`/`missing_latest`/`duplicate_number`, **`seriesPosition`**: `next_unread`/`first`/`last`), notes perso & externes, statuts & progression, dates absolues & relatives (`within_last`, `older_than`, `this_period`), fichiers & audio (format, taille, durée, codec, bitrate, chapitres, narrateur, abrégé), acquisition (`acquisitionStatus`, `monitored`), comics (personnages, équipes, créateurs par rôle), **complétude (`metadataPresence`)**, et **champs personnalisés**.
  - **5+ templates système pré-installés** (masquables par utilisateur) : *Ajouts récents*, *En cours*, *À lire*, *Mieux notés*, *Tomes suivants non lus*, *Trous dans mes séries*.
  - **Cache 2 niveaux** (invalidation sur mutation + à minuit UTC pour dates relatives), exposées dans le **Dashboard**, **Kobo Sync**, **OPDS** et **Komga**.

- **`REQ-06-03` [P1] Playlists Audio Polymorphes**
  - Playlists privées ordonnées par glisser-déposer mélangeant librement **livres audio** et **épisodes de podcasts**, lecture séquentielle en file d'attente, ajout/retrait par lot.

- **`REQ-06-04` [P2] Champs Personnalisés Utilisateur (Custom Fields)**
  - Inspirés des *Custom Columns* de Calibre : définition par l'admin de champs typés (`text`, `int`, `float`, `bool`, `rating`, `enum`, `date`, `multi_text`) affichables sur les fiches, éditables en table, filtrables dans les Magic Shelves et utilisables comme axe de restrictions d'accès.

---

## MOD-07 — Navigation, Dashboard, Recherche, Découverte & Actions Lot

### Exigences détaillées
- **`REQ-07-01` [P0] Dashboard Modulaire Personnalisable**
  - Bandeaux horizontaux activables et réordonnables par utilisateur combinant :
    - *Continuer à lire*, *Continuer à écouter*, *Continuer les séries* (prochain tome non lu, avec option masquer une série), *Nouveaux épisodes podcasts*, *Ajouts récents*, *Séries récentes*, *Terminés récemment*, *Découverte aléatoire* (1er tome des séries non commencées), *Réécouter / Relire*, *Nouveaux auteurs*, carrousels de **Bibliothèque**, d'**Étagère** ou de **Magic Shelf** spécifiques.
    - Widgets de synthèse (stats collection, séries presque complètes, alertes santé stockage/pipeline pour admins).

- **`REQ-07-02` [P0] Recherche Unifiée FTS5, Command Palette & Filtres Avancés**
  - **SQLite FTS5 (`unicode61 remove_diacritics 2`)** : recherche instantanée insensible aux accents et à la casse sur œuvres, auteurs, narrateurs, séries, épisodes podcasts, tags, genres, descriptions, ISBN/ASIN, notes personnelles.
  - **Command Palette globale (`Ctrl/Cmd+K`)** : recherche live + saut rapide vers bibliothèques, étagères, Magic Shelves, pages et actions.
  - **Recherche avancée combinée** (inclusion + exclusion multi-critères) et **30+ Facettes dynamiques** avec logique `AND` / `OR` / `NOT`, compteurs, et filtres `missing` (15 champs manquants).
  - **30+ critères de tri** (dont préfixes ignorés configurables `the`/`a`/`le`/`la`/`les` et **tri `random` paginable sans doublons** via graine déterministe) + **Pagination par curseur (Keyset)** sans dégradation `OFFSET`.

- **`REQ-07-03` [P0] Vues Catalogue & Actions par Lot (Bulk)**
  - 3 modes de vue mémorisés par contexte : **Grille moderne** (slider de taille couvertures live), **Étagère visuelle**, et **Vue Tableau Power-User** (TanStack Table : choix/ordre/largeurs de colonnes persistés + **édition inline cellule par cellule**).
  - Option **Collapse Series / Sub-Series** dans la grille.
  - **Sélection multiple (`Shift+Clic` + Select All sur jeu filtré)** ouvrant une barre d'actions flottante complète : Étagères/Collections, Statut lecture/Archivage, Lecture en file audio, Édition métadonnées (en bloc Overwrite/Append OU séquentielle un-par-un), Permuter Auteur↔Titre, Fetch/Quick-Match métadonnées, Verrouiller/Déverrouiller champs, Couvertures (régénérer/générer/uploader), Embed métadonnées / EPUB Fixer / Convertir, Réorganiser fichiers, Fusionner/Attacher doublons, Rescan, Télécharger ZIP (jusqu'à 40 items), Réinitialiser progression, Supprimer (soft/hard).

- **`REQ-07-04` [P1] Double Moteur de Recommandations**
  - **Recommandations intra-bibliothèque** : embeddings légers 128-dim (feature hashing) + Jaccard/Cosinus → 25 livres similaires locaux sur chaque fiche.
  - **Découverte externe (`/discover`)** : suggestions de nouveaux livres à acquérir basées sur les auteurs/séries/genres possédés, avec ajout en 1 clic, rejet par livre ou exclusion d'auteur.

---

## MOD-08 — Lecteurs Web Intégrés (Ebook, PDF, Comics/Mangas, TXT/DJVU)

### Exigences détaillées
- **`REQ-08-01` [P0] Lecteur Ebook (EPUB, KEPUB, MOBI, AZW3, FB2)**
  - Basé sur **Foliate.js** avec **streaming EPUB ressource par ressource** (`/api/v1/reader/epub/{fileId}/info` + `/file/{*path}`) pour éviter de télécharger l'archive entière, et réparation à la volée des `container.xml` corrompus.
  - Modes **Paginé** / **Défilement continu** / **Fixed-Layout**, 1 à 10 colonnes, largeur/hauteur max, taille police, interligne, graisse, justification, césure, RTL auto, contrôle `allowScriptedContent`.
  - **Polices** : éditeur, Serif, Sans, Mono, **Atkinson Hyperlegible**, + **upload de polices personnalisées** (`.ttf`/`.otf`/`.woff`/`.woff2`, 5 Mo max, 10 par utilisateur).
  - **Thèmes lecteur** : 13 palettes × Clair & Sombre (dont Sépia & AMOLED noir pur), portée **Globale ou Par Livre**.
  - **Outils de lecture** : TOC hiérarchique, **recherche plein texte intra-livre** groupée par chapitre, popover de position (temps restant chapitre & livre, saut `%`), **Surlignages** (4 styles × 5 couleurs par CFI), **Notes ancrées** (6 couleurs), **Signets**, Screen Wake Lock, gestes tactiles, zones de clic et raccourcis clavier (`?` aide).

- **`REQ-08-02` [P0] Lecteur PDF Double Mode (`Book` vs `Document` — `@embedpdf/pdfium` WASM)**
  - Basé sur **`@embedpdf/pdfium` WASM** isolé dans une route/iframe dédiée avec en-têtes `COOP: same-origin` / `COEP: credentialless` (ADR-06), sans perturber Chromecast ni le reste de la SPA.
  - Mode `Book` épuré (barres auto-masquantes, clair/sombre, spreads none/odd/even, zoom, recherche plein texte multi-pages, outline, signets, annotations synchronisées en BDD).
  - Mode `Document` avancé (miniatures, outils d'annotations complets, rotation, mot de passe PDF chiffré, impression/téléchargement conditionnés aux droits, **sauvegarde du PDF annoté sur le serveur** via `PUT` si `CAN_EDIT_METADATA`).

- **`REQ-08-03` [P0] Lecteur Comics / Mangas (CBZ, CBR, CB7, CBT)**
  - Pré-lecture serveur des dimensions d'images (en-têtes 64 Ko) pour éviter tout layout-shift et détecter les doubles pages panoramiques.
  - Rendu Canvas haute performance : **5 modes fit** (`FIT_PAGE`, `FIT_WIDTH`, `FIT_HEIGHT`, `ACTUAL_SIZE`, `AUTO`), **3 modes scroll** (`PAGINATED`, `INFINITE`, **Webtoon `LONG_STRIP`**), simple/double page avec décalage pair/impair + split panoramique, **RTL Manga (`D`)**, rotation 90° & miroir H/V, 3 fonds (Noir/Gris/Blanc).
  - **Fonctions avancées** : **Loupe grossissante interactive (`M`)**, **Diaporama auto-advance (`P`)**, double-clic zoom + pan, préchargement pages adjacentes, **inspecteur `ComicInfo.xml`**, téléchargement de la page courante, signets & notes par page, et **navigation directe tome précédent / suivant de la série**.

- **`REQ-08-04` [P1] Lecteur TXT/DJVU & Mode Hybride Lire + Écouter Simultané**
  - Lecteur TXT paginé léger + support DJVU optionnel.
  - **Superposition simultanée** : lorsqu'un audiobook est en lecture, l'ouverture de l'ebook associé redimensionne proprement le viewport au-dessus du lecteur audio persistant pour lire et écouter en parallèle (préparant également le support futur des EPUB3 Media Overlays / TTS `tts_position_cfi`).

---

## MOD-09 — Streaming Audio & Lecteur Audio Avancé

### Exigences détaillées
- **`REQ-09-01` [P0] Négociation Direct Play vs Transcodage / Remux HLS Dynamique**
  - Négociation par capacités client (`supportedMimeTypes`, `forceDirectPlay`, `forceTranscode`) :
    - **Direct Play** : transfert **zero-copy `FileChannel.transferTo`** (HTTP Byte-Range RFC 7233, `ETag`, option `X-Accel-Redirect`), enchaînement transparent multi-pistes et bascule automatique vers HLS en cas d'erreur de décodage navigateur.
    - **HLS Dynamique (`ffmpeg`)** : manifeste `.m3u8` VOD pré-généré par segments **MPEG-TS de 6 s**, `-c:a copy` par défaut avec **repli automatique AAC** pour codecs/conteneurs incompatibles (`flac`, `opus`, `wma`, `aiff`, `alac`, `ac3`...), **seek dynamique** (redémarrage FFmpeg + événement WebSocket `stream_reset`), `hls.js` avec retry 404 + repli natif Safari/iOS.
  - **Téléchargement d'audiobooks** : fichier unique direct ou **streaming ZIP `zip.Store` non compressé à la volée** pour les dossiers multi-pistes (avec filtrage anti-fuite inter-livres et stall deadline 5 min).

- **`REQ-09-02` [P0] Contrôles de Lecture, Chapitres, Sleep Timer & Chromecast**
  - Mini-player persistant en bas d'écran + vue étendue plein écran.
  - **Vitesse de lecture** : `0.5x` à `10.0x` (incréments `0.05` ou `0.1`, presets rapides) avec **recalcul dynamique des durées écoulées/restantes**.
  - **Sauts avant/arrière** configurables indépendamment (`10s`, `15s`, `30s`, `60s`, `2m`, `5m`).
  - **Chapitres** : tiroir liste, **Mode Piste Chapitre** (barre de progression sur le chapitre courant ou le livre entier), barre 3 couches (transcodé / bufferisé / lu + encoches chapitres + infobulle chrono/chapitre), chapitre précédent intelligent (>3s → début du chapitre courant).
  - **Sleep Timer** : presets (`5m`–`2h`), durée libre, **Fin de chapitre (EoC)**, ajustement à chaud (`±5m`/`±30m`), et **fondu sonore (fade-out) sur les 30 dernières secondes**.
  - **Signets audio** horodatés avec titre/note/couleur intégrés au Notebook unifié.
  - **File d'attente de lecture (Queue)** avec Auto-Play, alimentation depuis playlist/série/sélection.
  - **Media Session API** complète (avec `chapterInfo`) pour contrôles OS/Bluetooth/écran verrouillé.
  - **Chromecast** (HTTPS) : bascule à chaud sans perte de position + économiseur TV mosaïque 40 couvertures.

- **`REQ-09-03` [P0] Reprise Temps Réel Cross-Device & Sessions Hors-Ligne**
  - Synchronisation périodique de la `PlaybackSession` (seuil anti-écrasement 20s initial, puis toutes les 10s, toast alerte après 4 échecs).
  - Diffusion WebSocket sur toutes les sessions de l'utilisateur : **seek silencieux automatique** si le lecteur web est en pause, ou **bannière d'avertissement multi-sessions** si lecture simultanée sur un autre appareil.
  - Endpoint de réconciliation des sessions hors-ligne (`POST /api/v1/sessions/sync-local`) avec résolution par horodatage `updated_at`.

---

## MOD-10 — Gestion Complète des Podcasts

### Exigences détaillées
- **`REQ-10-01` [P1] Découverte, Abonnement RSS & OPML**
  - Recherche intégrée dans le répertoire **iTunes / Apple Podcasts (31 régions)** avec indicateur *Déjà dans la bibliothèque*.
  - Ajout direct par URL RSS (protégé SSRF, support encodages `ISO-8859-1`, `<enclosure>` + `<media:content>`, chapitres **Podcasting 2.0** et **Podlove Simple Chapters**).
  - **Import OPML** (prévisualisation + sélection + toggle auto-download) et **Export OPML 1.0** par bibliothèque.

- **`REQ-10-02` [P1] Téléchargement Automatique, Rétention & Tagging**
  - Planification par **expression cron par podcast**, mutualisée par le scheduler pour éviter la multiplication des timers.
  - Contrôles par podcast : `auto_download_episodes`, `max_new_episodes_to_download` (défaut 3), politique de rétention glissante **`max_episodes_to_keep`** (purge automatique des plus anciens épisodes + fichiers + playlists + progressions), et **circuit-breaker anti-flux morts** (désactivation auto + notification après `N` échecs consécutifs, défaut 24).
  - Sélection manuelle d'épisodes depuis la modale du flux RSS (recherche, tri, détection des déjà téléchargés par `guid` ou URL normalisée).
  - File de téléchargement sérialisée avec progression WebSocket, **pipe `ffmpeg -c:a copy`** injectant titre/podcast/description/date/couverture (repli téléchargement brut si échec), **Quick Match flou** des épisodes locaux déposés manuellement, et actions en lot (marquer lu, supprimer DB/disque, télécharger ZIP).

---

## MOD-11 — Suivi de Lecture/Écoute, Notebook, Statistiques & Objectifs

### Exigences détaillées
- **`REQ-11-01` [P0] Statuts, Progressions Multi-Niveaux & Notebook Unifié**
  - **9 statuts** (`UNREAD`, `READING`, `RE_READING`, `READ`, `PARTIALLY_READ`, `PAUSED`, `WONT_READ`, `ABANDONED`, `UNSET`) + drapeau **Archivé** par utilisateur + masquage sélectif de *Continue Listening/Reading/Series* + seuils auto-fin.
  - Progression suivie à la fois au niveau **Œuvre** (agrégée) et par **Fichier** (permettant de lire l'EPUB et d'écouter le M4B d'un même livre séparément ou synchronisés), avec réinitialisation granulaire par source.
  - Note personnelle par utilisateur (1–5 étoiles / demi-étoiles).
  - **Notebook unifié (`/notebook`)** : vue consolidée, filtrable et cherchable de tous les **Surlignages**, **Notes** et **Signets** (EPUB, PDF, CBX, Audio) avec **export Markdown et JSON**.

- **`REQ-11-02` [P1] Centre Analytique Complet & Year-in-Review**
  - **Sessions unifiées (`consumption_sessions`)** : enregistre toutes les sessions de lecture et d'écoute (appareil, OS, lecteur, `PlayMethod`, durée, delta progression, snapshot métadonnées).
  - **Statistiques Personnelles** : Heatmap 52 semaines + streaks, horloge circadienne 24h, jours préférés, vélocité de lecture/écoute, distribution des notes & comparaison avec notes communautaires, courbe d'abandon (*Drop-Off*), livres ajoutés vs terminés (TBR), avancement des séries, **Radars 8 axes *Reading DNA* & *Reading Habits*** (incluant `seriesOrderScore`), entonnoir d'écoute (`finish-funnel`).
  - **Objectifs annuels (*Reading & Listening Goals*)** *(valeur ajoutée Yolk absente des 4 apps)* : objectif annuel personnalisable par utilisateur en nombre de livres et/ou heures d'écoute/pages avec suivi de rythme (*ahead/behind schedule*).
  - **Year-in-Review** : récapitulatif annuel personnel et serveur, générant un **visuel PNG 800×800 sur Canvas** (3 variantes + mosaïque de couvertures sans erreur CORS via proxy même-origine + **Web Share API**).
  - **Statistiques Bibliothèque, Pipelines & Activité (Admin)** : croissance 24 mois, stockage disque, formats, langues, score métadonnées, flux Sankey des conversions, *Search Success Rate*, répartition par canaux (Web/Kobo/OPDS/Komga/Mobile), suivi `LOGIN_FAILED`, et **export CSV**.

---

## MOD-12 — Synchronisation Liseuses, Protocoles & Écosystème Externe

### Exigences détaillées
- **`REQ-12-01` [P0] Pont Triple de Synchronisation de Position**
  - Moteur central de traduction bidirectionnelle reliant **Lecteur Web (EPUB CFI)** ↔ **Kobo (`kobo_span_map` + `contentSourceProgressPercent`)** ↔ **KOReader (XPointer + `partialMD5` historique illimité)** ↔ **Hardcover.app (pages)**.
  - Lors de toute conversion EPUB→KEPUB, Yolk indexe automatiquement la `kobo_span_map` par `(file_id, file_hash)` pour obtenir une reprise au paragraphe près.

- **`REQ-12-02` [P0] Serveur Kobo Sync Complet (`/api/kobo/{token}/v1/...`)**
  - Jeton URL personnel révocable + rate-limiting sur échecs.
  - **Double mode** : **Proxy Kobo Store** (fusionne achats Kobo officiels + bibliothèque Yolk) OU **Mode 100 % hors-ligne sans compte Kobo** (émulation `/v1/auth/device`, `/v1/auth/refresh`, `/v1/auth/add-device`, discovery OIDC pour liseuses neuves/réinitialisées).
  - Sync incrémentale par snapshots + `X-Kobo-SyncToken`, mode sélectif par **Étagères classiques ET Magic Shelves**, **suppression bidirectionnelle** sur retrait d'étagère ou archivage, bouton *Force Full Sync*, et **cache-busting couvertures par `mtime`**.
  - Conversion à la volée **EPUB → KEPUB** (`kepubify` + `EPUB3FL` Fixed-Layout) et **CBZ/CBR/CB7 → EPUB → KEPUB** (compression JPEG configurable).
  - Sync bidirectionnelle **ReadingState**, **Notes 1–5 étoiles**, **Tags/Collections**, et interception des **Annotations Kobo** (`PATCH /api/v3/content/{id}/annotations`) stockées dans le Notebook Yolk **et** synchronisées vers **Hardcover Reading Journal** via calcul de progression caractère-par-caractère du spine EPUB.

- **`REQ-12-03` [P0] Serveur KOReader Sync (KOSync)**
  - Endpoints standards `/api/koreader/users/auth`, `/users/create`, `/syncs/progress`, `/syncs/progress/{hash}` (compatibles avec le plugin officiel KOReader via identifiants dédiés MD5) **ET** mode HTTP Basic Auth sécurisé (compatible avec le plugin léger dédié téléchargeable depuis `/kosync`).
  - Appariement résilient via la table historique `file_checksums` (`partialMD5` LuaJIT) + conversion CFI ↔ XPointer + propagation automatique vers statut, Kobo, lecteur web et Hardcover.

- **`REQ-12-04` [P0] Serveur OPDS 1.2 (+ OpenSearch 1.1) & API Komga**
  - **OPDS (`/opds`)** : comptes dédiés Basic Auth (ou API Key), **9 tris personnalisables par compte**, flux complets (Récents, Populaires, Mieux notés, Surprise, Bibliothèques, Auteurs, Séries, Genres, Tags, Langues, Formats, Étagères, **Magic Shelves**), **exposition granulaire des étagères** et **menu racine personnalisable par utilisateur**, respect strict des droits et restrictions de contenu (bloqué aux `requester`).
  - **API Komga (`/komga/api/v1/*`)** : compatibilité native Mihon/Tachiyomi/Komelia/Koma, bibliothèques, séries virtuelles (`group_unknown`), streaming réel des pages CBX **et PDF** (via `pdfium4j`, `?convert=png`), exposition des Magic Shelves en collections, et **Clean Mode (`?clean`)** allégeant les payloads JSON.

- **`REQ-12-05` [P1] Send-to-Kindle / Send-to-eReader (Email)**
  - Multi-fournisseurs **SMTP** (chiffré, privés ou partagés `shared=true`) **et Gmail OAuth 2.0**.
  - **Self-service appareils** par utilisateur + appareils partagés admin + envoi ad-hoc (si autorisé) + objet personnalisable (ex. `"convert"`).
  - **Auto-conversion préalable** si le format du livre n'est pas compatible avec la liseuse, envoi en 1 clic, et **Auto-Send différé à l'ingest** (1–60 min, persistant en BDD, routage par sous-dossier utilisateur).

- **`REQ-12-06` [P1] Flux RSS Ouverts, Partages Publics & Intégration Hardcover**
  - **Open RSS Feeds (`/feed/{slug}`)** : génère un flux Podcasting 2.0 (`itunes:`, `podcast:`, `googleplay:`) pour tout Audiobook, Podcast, Série, Étagère ou Playlist, régénéré paresseusement, avec `preventIndexing` et décalage `pubDate` ordonnant les pistes.
  - **Partages Publics (`/share/{slug}`)** : lien public temporaire (expiration auto) ou permanent, **mot de passe optionnel** (corrigé par rapport au champ dormant d'ABS), téléchargement activable/désactivable, page lecteur autonome adaptant son fond à la couleur de couverture, deep-link `?t=<sec>`, et reprise par cookie 30j.
  - **Hardcover.app Sync** : sync bidirectionnelle/sortante des statuts, progression en pages, annotations/surlignages (Notebook & Kobo → Journal Hardcover), Auto-Fetch planifié des IDs + file de révision, et **blacklist par livre** (progression et/ou annotations).

- **`REQ-12-07` [P1] API Compagnons, *arr & Adaptateur REST Audiobookshelf (`/abs`)**
  - API REST v1 documentée OpenAPI (**Scalar** `/api/docs`) + export catalogue keyset (`/api/v1/library/export`) + endpoint `/api/queue` compatible widgets *arr (Homepage/Homarr).
  - **Adaptateur REST compatible Audiobookshelf sous `/abs` (ADR-02, validé)** : implémente les endpoints REST consommés par les applications mobiles tierces iOS/Android (**Plappa**, **ShelfPlayer**, **Lissen**, **SoundLeaf**, **AudioBooth** — avec écoute hors-ligne, CarPlay et Android Auto : `/abs/login`, `/abs/status`, `/abs/api/libraries*`, `/abs/api/items/*/play`, `/abs/api/session/*`, `/abs/api/me/progress/*`, `/abs/hls/*`), **sans** serveur Socket.IO v4.

---

## MOD-13 — Utilisateurs, Authentification, Permissions & Sécurité

### Exigences détaillées
- **`REQ-13-01` [P0] Modes d'Authentification Multiples**
  - **Assistant premier démarrage (`/setup`)** créant le compte `root` unique (impossible à supprimer/rétrograder).
  - **Authentification locale** : **Argon2id** (OWASP 2024 : 64 MiB, `t=1`, `p=4`) protégé par **sémaphore anti-OOM** (max 2–4 slots) et **égalisation de timing (`HashOrDummy`)** anti-énumération ; politique de complexité configurable *(pas d'auto-inscription publique ouverte : comptes créés par admin ou provisionnés par OIDC/ForwardAuth — ADR-09)*.
  - **Sessions BFF sécurisées** : cookies `HttpOnly`/`Secure`/`SameSite=Lax` + rotation Refresh Token avec **fenêtre de grâce de 10 min** (anti-race mobile), **page Self-Service `/account/sessions`** listant appareils/IP/navigateurs avec révocation unitaire ou globale (`allDevices`), et révocation instantanée par `session_epoch` lors d'un changement de mot de passe.
  - **OIDC / SSO complet** : PKCE S256 (Web + Mobile avec whitelist URI de redirection), Auto-Discovery + **Testeur de diagnostic OIDC intégré**, auto-provisioning + liaison compte existant, **Group Mapping** (rôles/permissions/bibliothèques) ET **Advanced Claims Mapping JSON**, protection **anti-lockout** du dernier admin, mode SSO-only avec coupe-circuit env `YOLK_FORCE_DISABLE_OIDC=true`, RP-Initiated Logout et **Back-Channel Logout 1.0** déclenchant la révocation WebSocket instantanée `SESSION_REVOKED`.
  - **Forward Auth / Reverse Proxy** : en-têtes configurables (`Remote-User`, `Remote-Email`, `Remote-Groups`) avec **garde fail-closed** exigeant `YOLK_TRUSTED_PROXIES` explicite, et auto-création optionnelle.
  - **Modes additionnels** : **Guest / Anonyme** (opt-in lecture seule), **Connexion distante liseuse par Magic Link & QR Code** (validité 10 min), **Clés API** scopées par utilisateur (expiration, `last_used_at`, affichée 1 seule fois, jamais en query param sur mutations), et mode `local-only` protégé par `ALLOWED_HOSTS`. *(Hors périmètre cœur par décision ADR-09 : LDAP natif — délégué à OIDC/Authelia/Authentik/Keycloak — et stockage Google Drive — délégué à `rclone`.)*

- **`REQ-13-02` [P0] Modèle de Permissions Granulaires & Restrictions de Contenu**
  - **5 profils préconfigurés** (`root`, `admin`, `user`, `requester`, `guest`) sur une matrice d'environ **30 permissions booléennes granulaires** couvrant :
    - Lecture/Écoute (`CAN_READ`, `CAN_LISTEN`, `CAN_DOWNLOAD`, `CAN_SEND_EMAIL`, `CAN_SHARE_PUBLIC`, `CAN_CREATE_RSS`).
    - Catalogue & Fichiers (`CAN_UPLOAD`, `CAN_EDIT_METADATA`, `CAN_BULK_EDIT`, `CAN_DELETE_BOOK`, `CAN_MANAGE_LIBRARY`, `CAN_ACCESS_DROP`, `CAN_ORGANIZE_FILES`, `CAN_RUN_TOOLS`, `CAN_MANAGE_PUBLIC_SHELVES`).
    - Acquisition & Requêtes (`CAN_REQUEST`, `CAN_AUTO_APPROVE_REQUEST`, `CAN_MANAGE_REQUESTS`, `CAN_MANAGE_ACQUISITION`).
    - Sync & Protocoles (`CAN_SYNC_KOBO`, `CAN_SYNC_KOREADER`, `CAN_ACCESS_OPDS`, `CAN_ACCESS_KOMGA`).
    - Stats, Personnalisation & Admin (`CAN_VIEW_OWN_STATS`, `CAN_VIEW_LIBRARY_STATS`, `CAN_MANAGE_FONTS_ICONS`, `CAN_ACCESS_TASKS`, `CAN_MANAGE_METADATA_CONFIG`, `CAN_MANAGE_GLOBAL_SETTINGS`, `IS_ADMIN`).
  - **Rôle `requester` cloisonné** : soumis à une **allowlist fermée par défaut** sur le routeur + double token-bucket rate-limiter (recherches/requêtes et proxy images).
  - **Restrictions de contenu transverses** (appliquées sur Web, Recherche, OPDS, Komga, Kobo, RSS, API) : bibliothèques assignées + règles `ALLOW_ONLY` / `EXCLUDE` sur Catégories, Tags, Moods, `Explicit`, `AgeRating` (plafond strict) et Custom Fields.
  - **Suppression sécurisée d'utilisateur** : choix explicite `reassign` vs `purge` avec prévisualisation des comptages.

- **`REQ-13-03` [P0] Défenses Sécurité & Audit Log**
  - **Protection SSRF à 4 niveaux** (basée sur `InetAddressFilter` Spring Boot 4 + `RedirectGuard` retirant l'auth cross-origin) : `STRICT` (images/webhooks/RSS publics), `LAN`, `LAN_LOOPBACK`, `SERVICE` (indexeurs/clients/OIDC avec opt-in link-local pour Podman rootless `pasta`).
  - **Rédaction cryptographique déterministe des secrets** (masquage HMAC dans URLs, logs, erreurs, historique ; champs secrets write-only en API).
  - **CSRF BFF** (double-submit + en-tête custom), **Rate Limiting** (login IP + username + refresh + OPDS/Kobo), en-têtes HTTP stricts (CSP, HSTS, `X-Content-Type-Options`, COOP/COEP ciblés si WASM PDFium, `frame-ancestors` configurable), parsing XML anti-XXE, assainissement HTML (`OWASP Java HTML Sanitizer`).
  - **Journal d'Audit complet** (~50 actions : auth, OIDC, users, biblios, livres, métadonnées, acquisitions, requêtes, settings, tâches) avec IP, filtrage UI, et **résolution pays GeoIP opt-in** (base locale MaxMind/DB-IP ou service externe désactivé par défaut pour la confidentialité).

---

## MOD-14 — Tâches de Fond, Temps Réel & Notifications Multi-Canaux

### Exigences détaillées
- **`REQ-14-01` [P0] Orchestrateur de Tâches & Scheduler SQLite Persistant**
  - Exécution sur Virtual Threads / pools dédiés (pool mono-thread pour scans/embed FFmpeg afin d'éviter la saturation I/O et CPU).
  - Garantie **`SkipIfStillRunning`**, **persistance et réhydratation** des jobs différés (`auto_send`, conversions planifiées) après redémarrage, **annulation à chaud** (y compris annulation automatique des jobs d'un livre supprimé), **planification Cron éditable en UI**, et historique complet avec pourcentage temps réel.
  - Inventaire des tâches système : scans bibliothèques, Yolk Drop périodique, check downloads (15s), check stalled (5m), client health (15m), search wanted, author discovery, series monitoring, refresh metadata, podcast auto-download (crons mutualisés), Hardcover sync/lists, calcul recommandations, scan doublons, sauvegardes planifiées, purge corbeille/logs/sessions/caches, dépilement outbox notifications.

- **`REQ-14-02` [P0] Temps Réel (WebSocket / SSE)**
  - Diffusion ciblée par utilisateur ou par permission : avancement tâches & encodages FFmpeg, ajouts/mises à jour catalogue & Yolk Drop, progression lecture/écoute multi-appareils, stream de logs admin live, présence utilisateurs en ligne, santé stockage bibliothèques, et révocation instantanée `SESSION_REVOKED`.

- **`REQ-14-03` [P1] Moteur de Notifications à Outbox Persistante**
  - **Outbox SQLite (`notification_deliveries`)** avec retries, backoff exponentiel, revalidation SSRF à l'envoi, journal de livraison consultable en UI et auto-désactivation après N échecs consécutifs.
  - **Canaux supportés** : **Webhooks HTTP génériques** (payload normalisé + headers custom), **ntfy natif**, **Apprise API** (Discord, Telegram, Gotify, Slack, Pushover, Home Assistant, etc. — avec gestion native des clés réservées Apprise), et **Email SMTP**.
  - **Templates personnalisables `{{variable}}`** + **assainissement anti-mention** (`@everyone`, `<!channel>`, liens forgés Slack).
  - **Événements couverts (14+)** : `grabbed`, `bookImported`, `bookUpgraded`, `downloadFailed`, `bookAnnounced`, `requestCreated`, `requestResolved`, `podcastEpisodeDownloaded`, `rssFeedFailed`, `rssFeedDisabled`, `backupCompleted`, `backupFailed`, `systemHealthAlert`, `securityAlert`, `test`.

---

## MOD-15 — Administration, Sauvegardes SQLite & Observabilité

### Exigences détaillées
- **`REQ-15-01` [P0] Panneau de Configuration Typé & Recherchable**
  - Registre unique centralisant tous les réglages (type, défaut, bornes, portée Global/Biblio/User, flag `secret`).
  - **Barre de recherche instantanée dans les Settings**, auto-save avec feedback, réinitialisation par section.

- **`REQ-15-02` [P0] Sauvegardes à Chaud & Restauration Sécurisée**
  - **Backup SQLite cohérent à chaud** via `VACUUM INTO` sur une connexion lecture seule dédiée (zéro blocage applicatif), empaquetage optionnel en archive `.zip` incluant couvertures/polices/icônes/configs, planification cron, rétention configurable et garde-fou de taille max.
  - Upload/téléchargement de sauvegardes depuis l'UI.
  - **Restauration à froid atomique** : double `PRAGMA integrity_check` avant staging → fichier `.restore-pending` (`0600`) → permutation propre au redémarrage avant ouverture du pool WAL (zéro risque de corruption WAL).
  - **Vérification & réparation d'intégrité DB** accessibles en UI et en CLI (`yolk db-check`, `yolk db-repair`) + backup automatique avant toute migration Flyway.

- **`REQ-15-03` [P0] Observabilité, Logs Dynamiques & Santé Système**
  - **Double pipeline de logs** : stdout structuré JSON + ring buffer mémoire + fichiers quotidiens & logs dédiés par scan/job + **Console Logs temps réel dans l'UI** avec filtres par niveau et **bascule dynamique `DEBUG` / `INFO` à chaud sans redémarrage**.
  - **Sondes de santé** : `/health/live` (sans DB), `/health/ready` (DB `SELECT 1`), et **Tableau de Santé Admin** agrégeant avec timeouts indépendants et déduplication anti-hang NFS : espace disque/accès de chaque racine bibliothèque, clients de téléchargement, indexeurs, file d'attente, jobs périmés du scheduler, backups, et binaires natifs (`ffmpeg`, `kepubify`, `pdfium`, `calibre`).
  - **Métriques Prometheus** (`/actuator/prometheus`) + dashboard Grafana prêt à l'emploi + documentation interactive **OpenAPI Scalar** (`/api/docs`) + vérificateur de mises à jour GitHub avec changelog.
  - Outils de purge sélective des caches (vignettes couvertures, cache HLS, sauvegardes temporaires M4B/embed/ingest).

---

## MOD-16 — Expérience Utilisateur Vue.js, Thèmes, i18n & Accessibilité

### Exigences détaillées
- **`REQ-16-01` [P0] Design System, Thématisation & Mode E-Ink**
  - **Modes Clair / Sombre / Système / OLED Noir Pur** + palettes d'accentuation (toutes testées en contraste **WCAG AA** en CI), script anti-FOUC avant peinture, synchronisation du thème cross-device, et favicon SVG dynamique.
  - **Personnalisation** : icônes Lucide + SVG personnalisés, masquage d'entrées de barre latérale, persistance des filtres/tris dans l'URL, avatars utilisateurs.
  - **Mode Léger E-Ink automatique (ou commutable)** : vue HTML ultra-légère sans animations ni flous pour navigateurs de liseuses (Kindle, Kobo, Boox, Tolino) couplée à la connexion **Magic Link / QR Code**.

- **`REQ-16-02` [P0] Internationalisation, PWA, Onboarding & Accessibilité**
  - **Vue I18n** avec chunks de locales chargés paresseusement (`lazy-loaded`), langue par défaut serveur + surcharge utilisateur + `Accept-Language`, synchronisation `<html lang>` et formatage natif `Intl` dates/nombres (Français & Anglais complets dès J1).
  - **PWA installable** (manifeste, `display: standalone`, `safe-area` mobile, responsive mobile-first).
  - **Onboarding guidé** : wizard premier démarrage + **Checklist interactive** disparaissant une fois configurée + bannière d'alerte si le pipeline critique est bloqué + toast *"What's New"* après mise à jour.
  - **Accessibilité** : police **Atkinson Hyperlegible** activable en 1 clic dans le profil, navigation clavier complète + Command Palette + modale d'aide raccourcis `?`, ARIA rigoureux, descriptions visibles (jamais d'information critique uniquement en tooltip `title`).
