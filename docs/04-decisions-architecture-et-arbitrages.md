# 04 — Décisions d'Architecture Validées (ADR) & Feuille de Route

> Ce document consigne les **13 Décisions d'Architecture (ADR) validées** pour la fabrication de **Yolk**, résolvant explicitement toutes les tensions issues de la fusion de **Grimmory**, **Bindery**, **Audiobookshelf** et **Calibre-Web Automated**, ainsi que la **feuille de route incrémentale en 6 phases** prête pour le démarrage de la Phase 0.

---

## 1. Décisions d'Architecture Validées (ADR-01 à ADR-13)

<a id="adr-01"></a>
### ADR-01 — Image Docker Unique Embarquant Systématiquement Calibre CLI — `[VALIDÉ]`
- **Décision** : **Une seule image Docker unique (~780 Mo)** basée sur `eclipse-temurin:25-jre-noble` (Debian/Ubuntu glibc) embarquant **systématiquement Calibre CLI** (`ebook-convert`, `ebook-polish`), en plus de `ffmpeg`/`ffprobe`, `kepubify`, `pdfium4j` et `libarchive`/`7zz`.
- **Justification** : Élimine la gestion de variantes d'images et garantit 100 % de parité dès l'installation sur :
  - La conversion universelle de 33 formats (`MOBI/AZW3/FB2/DOCX/LIT/PDF → EPUB` pour Send-to-Kindle moderne et Kobo Sync, *Auto-Convert* à l'ingest, *Convert Library* en masse).
  - Le polissage structurel `ebook-polish -U` (upgrade EPUB2→EPUB3 + embedding couverture/métadonnées dans EPUB et AZW3).
  - Le support des plugins Calibre utilisateur montés dans `/config/calibre/plugins` (ex. `KFX Input`).
- **Mesures d'accompagnement** :
  - L'entrypoint exécute automatiquement le **patch ELF Qt6** (`strip --remove-section=.note.ABI-tag` sur `libQt6*.so*`) lorsque le noyau Linux hôte est `< 6.0` (compatibilité vieux NAS Synology/TrueNAS).
  - **Kindle EPUB Fixer 2.0** reste implémenté en **Java pur** (plus rapide, sans surcoût de démarrage Python), et `kepubify` reste utilisé pour `EPUB → KEPUB` (10× plus rapide et compatible `KoboSpanMap`).

---

<a id="adr-02"></a>
### ADR-02 — Écosystème Mobile & Adaptateur REST Compatible Audiobookshelf — `[VALIDÉ]`
- **Décision** : Exposer l'**API native Yolk (`/api/v1/*`)**, tous les **protocoles standards** (OPDS 1.2, Komga API, Kobo Sync, KOReader Sync, Open RSS Feeds), **plus un adaptateur REST compatible Audiobookshelf sous `/abs`** — **sans** serveur Socket.IO v4 / Engine.IO v4.
- **Justification** :
  - Débloque immédiatement les clients mobiles natifs les plus populaires (**Plappa**, **ShelfPlayer**, **Lissen**, **SoundLeaf**, **AudioBooth** — avec écoute hors-ligne, CarPlay et Android Auto), qui reposent sur l'API REST d'ABS (`/abs/login`, `/abs/status`, `/abs/api/libraries*`, `/abs/api/items/*/play`, `/abs/api/session/*`, `/abs/api/me/progress/*`, `/abs/hls/*`).
  - Évite la dette technique et l'immaturité d'un serveur Engine.IO/Socket.IO v4 en Java 25 (requis uniquement par l'app officielle `audiobookshelf-app`).
  - Garde le modèle interne et le BFF Yolk 100 % propres et indépendants.

---

<a id="adr-03"></a>
### ADR-03 — Réconciliation Hardlinks BitTorrent (*arr) vs Écriture Disque — `[VALIDÉ]`
- **Décision** : Politique **`SAFE_COPY_ON_WRITE` par défaut** (surchargeable par bibliothèque en `READ_ONLY` strict ou `IN_PLACE`).
- **Mécanisme** : Avant toute écriture sur un fichier média (metadata write, EPUB Fixer, `ebook-polish`, `ffmpeg embed`), Yolk lit `unix:nlink` :
  - Si `nlink > 1` en mode `SAFE_COPY_ON_WRITE` : Yolk écrit le résultat dans un fichier temporaire adjacent puis le renomme atomiquement (`rename()`), **rompant uniquement le hardlink côté bibliothèque** tout en laissant intact le fichier original côté `/downloads` pour le seeding BitTorrent, puis recalcule inode et historique `file_checksums`.
  - En mode `READ_ONLY` : aucune modification disque des fichiers médias ; métadonnées persistées en SQLite + sidecars JSON/OPF uniquement.

---

<a id="adr-04"></a>
### ADR-04 — Unification du Vocabulaire Métier entre les 4 Applications — `[VALIDÉ]`
| Concepts sources | Concept unifié Yolk | Règle d'unification |
|---|---|---|
| Grimmory `Shelf` + CWA `Shelf` + ABS `Collection` | **Étagère (`Shelf`)** | Privée ou publique, tri auto ou ordre manuel (`order`), synchro Kobo/OPDS, flux RSS si audio. |
| ABS `Playlist` | **Playlist Audio (`Playlist`)** | Distincte car **polymorphe** (mêle livres audio et épisodes podcasts dans un ordre d'écoute). |
| Grimmory `MagicShelf` + CWA `MagicShelf` | **Étagère Intelligente (`MagicShelf`)** | Moteur unique (60+ champs × 20 opérateurs + cache 2 niveaux + templates système + Kobo/OPDS/Komga). |
| Grimmory `Library` + ABS `Library` + Bindery `RootFolder` | **Bibliothèque (`Library`) + Racines (`LibraryRoot`)** | Une Bibliothèque possède 1..N `LibraryRoot` (typables `ANY`/`EBOOK`/`AUDIOBOOK`). |
| Grimmory `BookDrop` + CWA `Auto-Ingest` | **Yolk Drop (`/ingest`)** | Dossier surveillé unique, mode *Revue interactive* ou *Auto-Ingest direct* (ou seuil de confiance mixte). |
| Grimmory `ReadingSession` + ABS `PlaybackSession` | **Session (`ConsumptionSession`)** | Schéma unique couvrant Ebook, PDF, Comic, Audiobook et Podcast. |

---

<a id="adr-05"></a>
### ADR-05 — Build Maven & Couche d'Accès SQLite (Flyway + jOOQ + Double Pool) — `[VALIDÉ]`
- **Décision** : **Maven** (pas Gradle) + **Flyway** (`flyway-maven-plugin`) + **jOOQ Open Source (Apache-2.0)** (`jooq-codegen-maven`) + Spring `JdbcClient`, sur **Double Pool HikariCP** :
  - `writeDataSource` : `maximumPoolSize = 1`, `BEGIN IMMEDIATE`, `WAL`, `synchronous = NORMAL`, `busy_timeout = 5000`, `foreign_keys = ON`.
  - `readDataSource` : `maximumPoolSize = 6`, `PRAGMA query_only = ON`, dédié aux lectures UI/API/Protocoles/Santé.
  - Connexion isolée `mode=ro` dédiée à `VACUUM INTO` pour sauvegardes à chaud sans blocage.
- **Justification** : Contrôle SQL total et type-safe sur **FTS5 (`unicode61 remove_diacritics 2`)**, **JSON1**, **Window Functions** (*Reading DNA*), **Keyset pagination** et compilation dynamique des **Magic Shelves** (60+ champs), sans dialecte Hibernate SQLite communautaire non officiel et avec démarrage/RAM optimisés.

---

<a id="adr-06"></a>
### ADR-06 — Lecteur PDF Web (`@embedpdf/pdfium` WASM Isolé) — `[VALIDÉ]`
- **Décision** : **`@embedpdf/pdfium` WASM** isolé dans une route/iframe dédiée recevant les en-têtes `COOP: same-origin` et `COEP: credentialless` (`SharedArrayBuffer`).
- **Justification** : Fidélité PDFium maximale, double mode `Book` vs `Document` avec **annotations persistées et réécriture serveur du PDF annoté**, tout en isolant COOP/COEP pour ne jamais perturber Chromecast ni le reste de la SPA Vue 3. Toutes les couvertures externes sont proxifiées même-origine par le BFF (`/api/v1/images`).

---

<a id="adr-07"></a>
### ADR-07 — Protocole Temps Réel BFF → Vue.js — `[VALIDÉ]`
- **Décision** : **WebSocket Spring natif (JSON ou STOMP léger)** pour les flux persistants bidirectionnels (reprise audio multi-appareils, progression tâches/encodages, logs admin live, présence, `SESSION_REVOKED`) + **SSE (`text/event-stream`)** pour les flux unidirectionnels requête-réponse (recherche métadonnées multi-providers, couvertures DuckDuckGo/AudiobookCovers).
- **Justification** : Pas de dépendance Socket.IO (cf. ADR-02), compatibilité native avec `YOLK_BASE_PATH` et Virtual Threads Java 25.

---

<a id="adr-08"></a>
### ADR-08 — Persistance des Métadonnées (SQLite Source de Vérité + Sidecars & Embedding Opt-In) — `[VALIDÉ]`
- **Décision** : `/config/yolk.db` est la source de vérité runtime (performances FTS5, Magic Shelves, multi-utilisateurs). En complément, chaque bibliothèque peut activer l'export/sync de sidecars **`metadata.json`** et/ou **`metadata.opf`**, ainsi que l'écriture embarquée dans les fichiers protégée par ADR-03 (`SAFE_COPY_ON_WRITE`).

---

<a id="adr-09"></a>
### ADR-09 — Modèle Multi-Utilisateurs & Dégraissage des Héritages Calibre-Web — `[VALIDÉ]`
- **Décision** :
  - **Modèle catalogue partagé multi-utilisateurs** : bibliothèques assignables par utilisateur (une bibliothèque privée reste possible en l'assignant à un seul compte), moteur complet de **restrictions de contenu** (`ALLOW_ONLY`/`EXCLUDE`), progressions/étagères/notes privées.
  - **Auth moderne complète** : Local (**Argon2id** + sémaphore anti-OOM + `HashOrDummy`), **OIDC PKCE Web+Mobile** (Back-Channel Logout, Group & Advanced Claims Mapping, anti-lockout, Diagnostic Tester), **Forward Auth fail-closed**, **Magic Link / QR Code liseuse**, **API Keys**, et **Guest** lecture seule opt-in.
  - **Explicitement exclus du cœur** : stockage distant **Google Drive** (délégué à `rclone`), **LDAP/Active Directory natif** (délégué aux IdP OIDC type Authentik/Authelia/Keycloak), **auto-inscription publique par email** et cloisonnement multi-tenant dupliqué.

---

<a id="adr-10"></a>
### ADR-10 — Périmètre des Sources d'Acquisition (*arr) — `[VALIDÉ]`
- **Décision** : **Périmètre Bindery complet**, activable/masquable via un interrupteur global UI :
  - Protocoles standards **Newznab**, **Torznab**, **synchronisation Prowlarr** (catégories `100xxx`/MAM incluses).
  - **7 clients de téléchargement** : SABnzbd, NZBGet, qBittorrent, Transmission, Deluge, rTorrent (HTTP/SCGI) et **`slskd >= 0.26.0` cantonné au mode interactif/manuel** avec garde-fous stricts.
  - **Aucun scraper web fragile** (Anna's Archive / Z-Library / LibGen / IRC) dans le cœur ; le dossier surveillé **Yolk Drop (`/ingest`)** reste le point d'entrée universel pour tout outil externe.

---

<a id="adr-11"></a>
### ADR-11 — Licence Permissive Clean-Room & Politique de Dépendances — `[VALIDÉ]`
- **Décision** : **Licence permissive (Apache-2.0 ou MIT)** pour tout le code source *clean-room* de Yolk.
- **Règles strictes vérifiées en CI** :
  - **Zéro dépendance GPL ou AGPL liée** dans le Fat JAR Java ni dans le bundle Vue.js (ex. pas de `junrar` — remplacer par `libarchive`/BSD ou `7zz` CLI ; jOOQ OSS Apache-2.0 ; `pdfium4j`/PDFium Apache-2.0 ; Foliate.js MIT).
  - Les outils externes sous licence GPL/LGPL (**Calibre CLI**, **`ffmpeg`**) sont strictement invoqués en **sous-processus CLI isolés (`ProcessBuilder`)** et documentés dans un fichier `THIRD_PARTY_NOTICES` embarqué dans le dépôt et l'image Docker.

---

<a id="adr-12"></a>
### ADR-12 — Garde-Fous d'Ingénierie & Contrats CI — `[VALIDÉ]`
Intégrés dès la Phase 0 :
1. **Audit automatisé de licences** (Maven + npm) bloquant toute dépendance copyleft liée.
2. **Contrat OpenAPI → TypeScript** : `springdoc-openapi` génère `openapi.json`, utilisé pour générer automatiquement les types Vue 3 (`openapi-typescript`), vérifié en CI contre toute dérive.
3. **Tests d'invariance Unicode NFC/NFD** (`normdrift`) sur tous les normalisateurs de titres/auteurs/chemins.
4. **Tests de contraste WCAG AA automatisés** sur toutes les palettes de thèmes Vue 3.
5. **Tests d'intégration SQLite réelle** (concurrence WAL double-pool, `VACUUM INTO`, `.restore-pending`, FTS5, `foreign_key_check`) et tests de contrats protocolaires (Newznab/Torznab, Kobo, KOReader, OPDS, Komga, `/abs`).

---

<a id="adr-13"></a>
### ADR-13 — Structure du Monorepo Maven + Vue.js (Sans Spring Modulith) — `[VALIDÉ]`
- **Décision** : **Monorepo à 2 répertoires racines (`backend/` + `frontend/`) sans Spring Modulith** :
  - `backend/` : projet **Maven** unique (`groupId: eu.pajonti.yolk`) Java 25 / Spring Boot 4 structuré par **packages métier simples et explicites** (`catalog`, `ingestion`, `acquisition`, `metadata`, `readers`, `audio`, `podcasts`, `protocols`, `security`, `ops`, `shared`), facilement compréhensible et maintenable par tout contributeur Spring sans la complexité d'événements/annotations de Spring Modulith.
  - `frontend/` : **`npm` + Vite + Vue 3 + TypeScript + Pinia + TanStack Query/Table/Virtual + Tailwind 4 + Reka UI**.
  - Dev local : Vite HMR (`:5173`) proxifié vers Spring (`:8080`).
  - Build production : `Dockerfile` multi-stage à la racine + profil Maven optionnel `-Pbundle-frontend` (`frontend-maven-plugin`) pour empaqueter le Fat JAR complet hors Docker.

---

## 2. Feuille de Route de Fabrication Validée (6 Phases)

L'ordre retenu place **l'Acquisition *arr (Bindery) dès la Phase 2**, immédiatement après le socle Catalogue & Lecteurs Web, afin de valider très tôt le modèle `Work → Edition + Dual-Slot Ebook/Audiobook` et la politique `SAFE_COPY_ON_WRITE` de bout en bout.

```mermaid
flowchart LR
    P0["Phase 0 : Socle Maven, SQLite Double-Pool, Auth & Shell Vue 3"] --> P1["Phase 1 : Catalogue Unifié, Scanner, Yolk Drop, Métadonnées & Lecteurs Web"]
    P1 --> P2["Phase 2 : Acquisition *arr (Bindery), Veille, Validation, Requêtes & Outbox"]
    P2 --> P3["Phase 3 : Audio HLS/FFmpeg, Outils M4B/Chapitres, Podcasts & Adaptateur /abs"]
    P3 --> P4["Phase 4 : Liseuses & Protocoles (Kobo, KOReader, OPDS, Komga, Email, RSS, E-Ink)"]
    P4 --> P5["Phase 5 : Conversions Calibre, EPUB Fixer, Doublons, Migrations & Stats DNA"]
```

| Phase | Périmètre fonctionnel livré | Critère de validation ("Done") |
|---|---|---|
| **Phase 0 — Socle, Sécurité & Packaging** | Monorepo `backend/` (Maven `eu.pajonti.yolk` Java 25 / Spring Boot 4 / Flyway / jOOQ OSS / SQLite Double-Pool WAL + FTS5) + `frontend/` (`npm`/Vite/Vue 3/Tailwind 4/Reka UI) + `Dockerfile` unique Debian/Temurin 25 (embarquant `ffmpeg`, `kepubify`, `pdfium4j`, `libarchive`, Calibre CLI + patch Qt6) + Auth (Local Argon2id, OIDC PKCE/Back-Channel, Forward Auth fail-closed, API Keys, Guest, RBAC, Restrictions) + Settings typés + Backup `VACUUM INTO` / `.restore-pending` + Logs UI `DEBUG` à chaud + Healthchecks + CI licences & OpenAPI→TS. | Image Docker unique buildée et opérationnelle, `/setup` crée `root`, login BFF cookie+CSRF, OIDC testé, backup & restauration validés, contrat OpenAPI→TS vert. |
| **Phase 1 — Catalogue, Yolk Drop & Lecteurs Web** | Multi-bibliothèques (`BOOK_PER_FILE`/`BOOK_PER_FOLDER`, `SAFE_COPY_ON_WRITE`), Modèle `Work` → `Edition` + `MediaFile` (dual-slot + livres physiques + `ComicMetadata` + `Author` avec alias/IDs + `Series` N:N), Watcher hybride + Webhook NAS + suivi déplacements (inode + fingerprint), Upload fichiers/dossiers, **Yolk Drop** (mode revue + auto-ingest), Extracteurs embarqués, Agrégateur métadonnées (OpenLibrary, Google, Hardcover, BnF, DNB, Audible, Audnexus, ComicVine + Custom OpenAPI + matrice `p1→p4` + verrous), Étagères + **Magic Shelves**, Dashboard, Recherche FTS5 + Command Palette + Facettes/Keyset, **Lecteurs Web** (Foliate streaming EPUB, `@embedpdf/pdfium` WASM isolé, CBX Webtoon/RTL/Loupe) + Notebook unifié. | Scanner 5 000 livres rapidement, lire EPUB/PDF/CBZ/MOBI dans le navigateur avec surlignages/notes/reprise, filtrer par Magic Shelves. |
| **Phase 2 — Acquisition *arr, Requêtes & Outbox** | **Module Bindery complet** (activable par switch global) : Veille Auteurs (`all`/`future`/`latest`/`series`) & Séries (`book_search_holds`, diff/fill Hardcover, calendrier `/calendar`, Discover externe), Indexeurs Newznab/Torznab + sync Prowlarr + cascade 4 niveaux (articles élidés FR/IT, anti-*canned feeds*), Profils Qualité/Métadonnées/Délais + Scoring + Upgrades, **7 Clients DL** (SABnzbd, NZBGet, qBittorrent, Transmission, Deluge, rTorrent, `slskd` interactif) + **Path Doctor 8 étapes & sonde hardlink**, FSM 11 états + Validation (`formatsniff`, langue, Content Check, ZIP Usenet), Blocklist & Reject Import 1-clic, Pair Gating Storyteller, **Workflow Requêtes** (`requester` cloisonné + auto-approbation), **Outbox Notifications** (Webhooks, ntfy, Apprise). | Suivre un auteur, grabber auto ebook + audiobook, valider les fichiers, hardlinker sans casser le seeding (`SAFE_COPY_ON_WRITE` vérifié), gérer les requêtes et notifier via ntfy/Apprise. |
| **Phase 3 — Audio HLS, Outils FFmpeg, Podcasts & `/abs`** | Streaming Audio Direct Play zero-copy + **HLS dynamique FFmpeg**, lecteur audio persistant Vue 3 (`0.5x–10x`, chapitres, sleep timer + fade-out, bookmarks, queue, Chromecast, MediaSession), **reprise temps réel WebSocket cross-device**, superposition Lire+Écouter, **Outils Audio 100 % FFmpeg** (Merge M4B, Embed Metadata/Cover/Chapters, Éditeur chapitres + Audnexus + OverDrive MediaMarkers), **Module Podcasts complet** (iTunes 31 régions, RSS/OPML, cron mutualisé auto-download, rétention, circuit-breaker, tagging FFmpeg), Playlists polymorphes, **Adaptateur REST compatible Audiobookshelf sous `/abs`**. | Écouter un FLAC/M4B en HLS sur le web **et** via Plappa/ShelfPlayer/Lissen sur `/abs`, fusionner un dossier MP3 en M4B, auto-télécharger 10 podcasts. |
| **Phase 4 — Liseuses, Protocoles & Partages** | **Pont Triple de Position** (`KoboSpanMap ↔ CFI ↔ KOReader XPointer` + historique illimité `partialMD5`), **Kobo Sync** (offline + proxy + KEPUB + CBX→KEPUB + Magic Shelves + suppression 2-voies + annotations), **KOReader Sync**, **OPDS 1.2** (+ Magic Shelves + menus custom), **API Komga** (+ Clean Mode + PDF streaming), **Send-to-eReader** (SMTP/Gmail + auto-conversion Calibre + Auto-Send sous-dossier), **Open RSS Feeds**, **Partages publics `/share/:slug`**, **Hardcover Sync** (progression + annotations), **Mode Léger E-Ink + Login Magic Link / QR Code**. | Synchroniser le même EPUB entre Kobo, KOReader, Web et Hardcover sans perte de position ; lire ses mangas dans Mihon via Komga ; envoyer un `.azw3` converti auto vers Kindle. |
| **Phase 5 — Pipelines Calibre, Doublons, Migrations & Stats** | **Auto-Convert & Convert Library** (Calibre CLI 33 formats + `ebook-polish -U`), **Kindle EPUB Fixer 2.0** natif Java, **Détection & Auto-résolution Doublons** (5 signaux + 6 stratégies), **Suite Migrations avec Rollback** (Calibre `metadata.db`, ABS, Readarr, Grimmory, Goodreads CSV), **Centre Analytique Complet** (Reading DNA, Heatmaps, Search Success, Sankey, Objectifs annuels, **Year-in-Review PNG 800×800**), Metadata Manager, Couvertures procédurales + Smart Crop, Custom Fields, Audit Log + GeoIP, Prometheus/Grafana. | Migrer une bibliothèque Calibre + ABS complète avec rollback testable, convertir/réparer/dédoublonner en masse, consulter son Reading DNA et exporter son Year-in-Review. |
