# Analyse Exhaustive d'Audiobookshelf (`advplyr/audiobookshelf`)

- **Version analysée** : `2.39.0` (`buildNumber: 1`, `package.json`)
- **Licence** : GNU GPL-3.0 (`package.json`, `LICENSE`)
- **Sources inspectées** : Code source complet (`server/`, `client/`, `index.js`, `Dockerfile`, `custom-metadata-provider-specification.yaml`) et documentation officielle (`audiobookshelf-docs/`).

---

## 1. Identité, Stack Technique & Architecture Runtime

### 1.1 Identité & Positionnement
Audiobookshelf est un serveur auto-hébergé de streaming et de gestion pour **livres audio (audiobooks)** et **podcasts** (avec support secondaire des ebooks/PDF/comics). Il fonctionne comme un serveur HTTP/WebSocket monolithique léger sans dépendance externe obligatoire (base de données SQLite embarquée dans un fichier unique).

### 1.2 Stack Backend
- **Runtime** : Node.js `>= 24` (`package.json`, image Docker `node:24-alpine` dans `Dockerfile`). Le serveur est écrit en JavaScript annoté JSDoc et compilé/transpilé via TypeScript (`tsc -p tsconfig.server.json` avec `allowJs: true` vers `dist-server/`, point d'entrée `index.js` → `dist-server/Server.js` ou `server/Server.js`).
- **Framework HTTP & Temps réel** :
  - **Express 4** (`express` ^4.21.2) : routage segmenté en 3 routeurs principaux (`server/routers/ApiRouter.js`, `server/routers/HlsRouter.js`, `server/routers/PublicRouter.js`) + routes racine dans `server/Server.js` (`/status`, `/ping`, `/healthcheck`, `/init`, `/login`, `/logout`, `/auth/*`, `/feed/:slug/*`, `/hls/:stream/:file`, `/public/*`, `/api/*`).
  - **Socket.IO 4** (`socket.io` ^4.8.1) géré par `server/SocketAuthority.js` : monté simultanément sur `/socket.io` et `${ROUTER_BASE_PATH}/socket.io` (pour compatibilité clients mobiles & reverse proxy), avec authentification par JWT sur événement `auth` (`server/SocketAuthority.js`).
- **Base de données & Extension Unicode** :
  - **SQLite3** (`sqlite3` ^5.1.7) + **Sequelize 6** (`sequelize` ^6.37.7) dans `server/Database.js`. Fichier unique `absdatabase.sqlite` stocké dans `CONFIG_PATH` (doit être sur disque local, jamais sur montage réseau — `audiobookshelf-docs/docs/documentation/install/11.env-configuration.md`).
  - **Transaction mode** : `transactionType: 'IMMEDIATE'` (évite les deadlocks SQLite en écriture concurrente — `server/Database.js`).
  - **Extension native `libnusqlite3`** (`nunicode-sqlite` v1.2, chargée via `loadExtension(NUSQLITE3_PATH)`) : ajoute la fonction SQL `unaccent()` et les pliages Unicode pour la recherche insensible aux accents (`TextSearchQuery` dans `server/Database.js`).
  - **Triggers SQLite natifs** : maintiennent automatiquement les colonnes dénormalisées de tri sur `libraryItems` (`title`, `titleIgnorePrefix`, `authorNamesFirstLast`, `authorNamesLastFirst` — `server/Database.js`, migrations).
  - **Pragmas SQLite configurables** par variables d'environnement : `SQLITE_MMAP_SIZE`, `SQLITE_CACHE_SIZE`, `SQLITE_TEMP_STORE` (`server/Database.js`).
- **Migrations bidirectionnelles** : **Umzug** (vendorisé dans `server/libs/umzug`) géré par `server/managers/MigrationManager.js` (15 migrations dans `server/migrations/` de `v2.15.0` à `v2.35.0`). Particularité majeure : supporte les **migrations montantes (UP) ET descendantes (DOWN / downgrade)** en recopiant les scripts dans `/config/migrations/` et en effectuant un backup automatique `absdatabase.backup.sqlite` avant migration (et `absdatabase.failed.sqlite` en cas d'échec).
- **Authentification & Sécurité** : `passport`, `passport-local`, `passport-jwt`, `openid-client` (OIDC avec PKCE S256), `express-session` + `memorystore`, `express-rate-limit`, `ssrf-req-filter`, `cookie-parser`, `bcryptjs` (vendorisé), `jsonwebtoken` (vendorisé).
- **Traitement fichiers, médias & réseau** : `axios`, `nodemailer`, `xml2js`, `htmlparser2`, `node-unrar-js`, `lru-cache`, `p-throttle`, `uuid`, `semver`, `dotenv`.
- **Dépendances vendorisées (`server/libs/`)** : 35 modules embarqués directement dans le dépôt (`archiver`, `bcryptjs`, `busboy`, `dateAndTime`, `expressFileupload`, `fastSort`, `fluentFfmpeg`, `fsExtra`, `fusejs`, `jsonwebtoken`, `libarchive`, `nodeCron`, `nodeFfprobe`, `nodeStreamZip`, `rss`, `sanitizeHtml`, `uaParser`, `umzug`, `watcher`, `xml`, etc.) afin de permettre le packaging natif autonome Windows/Linux sans dépendances externes fragiles.

### 1.3 Binaires Externes (FFmpeg / FFprobe / libnusqlite3 — Absence de `tone`)
- **`ffmpeg` & `ffprobe`** : indispensables pour le probing audio (`server/utils/prober.js`), la génération/redimensionnement de couvertures (`server/managers/CoverManager.js`, `server/managers/CacheManager.js`), le transcodage HLS (`server/objects/Stream.js`), la fusion/encodage M4B (`server/managers/AbMergeManager.js`), l'injection de tags/chapitres (`server/managers/AudioMetadataManager.js`) et le tagging des épisodes podcasts téléchargés (`server/managers/PodcastManager.js`).
  - En Docker (`Dockerfile`), les binaires proviennent des dépôts Alpine (`apk add ffmpeg`).
  - Hors Docker, `server/managers/BinaryManager.js` vérifie et télécharge automatiquement `ffmpeg` / `ffprobe` (v5.1 depuis `ffbinaries.com`) ainsi que `libnusqlite3` v1.2 (depuis GitHub) sauf si `SKIP_BINARIES_CHECK=1`.
- **Point critique vérifié dans le code : `tone` a été totalement supprimé** (0 occurrence dans tout le dépôt). Toutes les opérations d'écriture de métadonnées, de couvertures intégrées et de chapitres dans les fichiers audio reposent désormais exclusivement sur `ffmpeg` (`server/utils/ffmpegHelpers.js` : `addCoverAndMetadataToFile` + `writeFFMetadataFile`).

### 1.4 Stack Frontend
- **Client Web principal (`client/`)** : **Nuxt 2.18.1** en mode SPA statique (`ssr: false`, `target: 'static'` dans `client/nuxt.config.js`), **Vue 2**, **Tailwind CSS v4**, **Material Symbols**, `@nuxtjs/pwa` (manifeste PWA standalone, Workbox offline désactivé), `nuxt-socket-io`, `hls.js` 1.5.7, `epubjs` 0.3.88, `@teckel/vue-pdf` 4.3.5, `libarchive.js` 1.3.0 (WASM CBZ/CBR côté navigateur), `fast-average-color`, `trix` (éditeur riche), `vuedraggable`, `vue-toastification`.
- **Client expérimental Next.js/React** : `readme.md` indique que le client Vue 2 est gelé au profit d'une réécriture React/Next.js ; `server/Server.js` et `index.js` supportent déjà le service d'un frontend alternatif via la variable `REACT_CLIENT_PATH`.

### 1.5 Architecture Docker, Réseau & Cache
- **Dockerfile multi-stage (`Dockerfile`)** : 4 stages sur `node:24-alpine` (`build` client + server → `production` minimaliste avec `ffmpeg`, `libnusqlite3.so`, `tzdata`, port `80` exposé, volumes `/config` et `/metadata`, `HEALTHCHECK` sur `http://127.0.0.1/healthcheck`).
- **Modes d'écoute (`server/Server.js`)** :
  - TCP classique `HOST:PORT` (défaut `PORT=3333` hors Docker, `80` en Docker).
  - **Socket Unix** : si `HOST` commence par `unix/` (ex. `unix/path/to.sock`), écoute sur le socket Unix avec `chmod 0666` et nettoyage automatique au démarrage.
- **Sous-chemin & Reverse Proxy** : `ROUTER_BASE_PATH` (défaut `/audiobookshelf` normalisé) + support natif **`X-Accel-Redirect`** pour Nginx (`USE_X_ACCEL=1`) permettant à Nginx de servir directement les fichiers audio/ebooks/téléchargements sans saturer Node.js (`server/Server.js`, `server/routers/ApiRouter.js`, `server/routers/PublicRouter.js`).
- **Cache API en mémoire (`server/managers/ApiCacheManager.js`)** : cache LRU (`max: 1000` entrées, `maxSize: 10 Mo`, TTL 30 min sur `/personalized`) appliqué sur `GET /api/libraries*` (court-circuité pour `sort=random`), invalidé automatiquement par les hooks Sequelize — avec **invalidation chirurgicale** excluant les tables à forte fréquence d'écriture (`session`, `mediaProgress`, `playbackSession`, `device`) afin que la synchronisation d'écoute ne vide pas le cache du catalogue.

### 1.6 Variables d'Environnement Exhaustives
Identifiées via `index.js`, `server/Server.js`, `server/Database.js`, `server/auth/TokenManager.js`, `server/utils/rateLimiterFactory.js`, `server/managers/BackupManager.js`, `server/managers/BinaryManager.js` et `audiobookshelf-docs/docs/documentation/install/11.env-configuration.md` :

| Catégorie | Variable | Défaut | Rôle |
| --- | --- | --- | --- |
| **Système de fichiers** | `CONFIG_PATH` | `./config` | Répertoire config & DB SQLite (disque local requis) |
| | `METADATA_PATH` | `./metadata` | Cache, couvertures, streams HLS, logs, backups |
| | `BACKUP_PATH` | `./metadata/backups` | Dossier des sauvegardes (verrouille le réglage UI) |
| | `REACT_CLIENT_PATH` | *(unset)* | Chemin du build client React/Next.js expérimental |
| **Binaires** | `FFMPEG_PATH` | `ffmpeg` | Chemin binaire `ffmpeg` |
| | `FFPROBE_PATH` | `ffprobe` | Chemin binaire `ffprobe` |
| | `NUSQLITE3_PATH` | *(auto)* | Chemin extension SQLite `libnusqlite3.so` |
| | `SKIP_BINARIES_CHECK` | `0` | Ignore la vérification/téléchargement auto des binaires |
| **Réseau & Proxy** | `HOST` | *(all)* | Interface TCP ou socket Unix (`unix/...`) |
| | `PORT` | `3333` (Docker `80`) | Port TCP d'écoute |
| | `ROUTER_BASE_PATH` | `/audiobookshelf` | Préfixe d'URL (normalisé) |
| | `USE_X_ACCEL` | `0` | Active l'en-tête Nginx `X-Accel-Redirect` |
| | `EXP_PROXY_SUPPORT` | `0` | Respecte `HTTP_PROXY`/`HTTPS_PROXY` (désactive le filtre SSRF) |
| | `ALLOWED_DEV_ORIGINS` | *(unset)* | Origines CORS additionnelles en développement |
| **Sécurité & Auth** | `JWT_SECRET_KEY` | *(aléatoire)* | Clé secrète JWT (ne pas changer après déploiement) |
| | `ACCESS_TOKEN_EXPIRY` | `3600` (1h) | Durée de vie du JWT d'accès (secondes) |
| | `REFRESH_TOKEN_EXPIRY` | `2592000` (30j) | Durée de vie du refresh token (secondes) |
| | `REFRESH_TOKEN_GRACE_PERIOD` | `600` (10m) | Délai de grâce d'un refresh token juste pivoté |
| | `RATE_LIMIT_AUTH_WINDOW` | `600000` (10m) | Fenêtre de rate limiting auth (ms) |
| | `RATE_LIMIT_AUTH_MAX` | `40` | Tentatives max échouées avant blocage (`0` = désactivé) |
| | `RATE_LIMIT_AUTH_MESSAGE` | *(défaut)* | Message personnalisé de rate limiting |
| | `ALLOW_CORS` | `0` | Autorise CORS global si `'1'` |
| | `ALLOW_IFRAME` | `0` | Autorise l'intégration en `<iframe>` (désactive `CSP frame-ancestors 'self'`) |
| | `DISABLE_SSRF_REQUEST_FILTER` | `0` | Désactive le filtre SSRF (utile pour podcasts auto-hébergés) |
| | `SSRF_REQUEST_FILTER_WHITELIST` | *(vide)* | Liste de domaines (séparés par virgules) exemptés du filtre SSRF |
| **Podcasts & Perf DB** | `PODCAST_DOWNLOAD_TIMEOUT` | `30000` (30s) | Timeout de connexion/téléchargement des flux/épisodes |
| | `MAX_FAILED_EPISODE_CHECKS` | `24` | Nb d'échecs RSS consécutifs avant désactivation auto (`0` = infini) |
| | `SQLITE_MMAP_SIZE` | *(unset)* | Pragma SQLite `mmap_size` |
| | `SQLITE_CACHE_SIZE` | *(unset)* | Pragma SQLite `cache_size` |
| | `SQLITE_TEMP_STORE` | *(unset)* | Pragma SQLite `temp_store` |
| | `QUERY_LOGGING` | *(unset)* | `log` ou `benchmark` pour journaliser les requêtes SQL |
| | `QUERY_PROFILING` | *(unset)* | Profiling expérimental de requêtes filtres |
| **Runtime** | `NODE_ENV` | `production` | Mode Node.js (`production` / `development`) |
| | `SOURCE` | *(unset)* | Source d'installation affichée dans l'UI (`docker`, `debian`, `rpm`, etc.) |

---

## 2. Modèle de Domaine & Entités

La base de données SQLite (`absdatabase.sqlite`) est modélisée via **25 modèles Sequelize** dans `server/models/` (+ 2 tables de suivi des migrations `SequelizeMeta` et `migrationsMeta`). Les relations polymorphes sont abondamment utilisées (`mediaId`/`mediaType`, `mediaItemId`/`mediaItemType`, `entityId`/`entityType`).

### 2.1 Utilisateurs, Sessions & Clés API
- **`users`** (`server/models/User.js`) : `id` (UUID), `username` (unique), `email`, `pash` (hash bcrypt, peut être null pour `root` initial ou compte OIDC pur), `type` (`'root' | 'admin' | 'user' | 'guest'`), `token` (ancien token JWT hérité), `isActive`, `isLocked`, `lastSeen`, `permissions` (JSON : 11 droits granulaires + listes bibliothèques/tags), `bookmarks` (JSON : tableau `{ libraryItemId, title, time, createdAt }`), `extraData` (JSON : `authOpenIDSub`, `seriesHideFromContinueListening[]`).
- **`sessions`** (`server/models/Session.js`) : sessions JWT modernes. `id`, `userId` (FK `users`), `refreshToken`, `lastRefreshToken`, `lastRefreshTokenExpiresAt` (période de grâce anti-race condition mobile), `userAgent`, `ipAddress`, `expiresAt`.
- **`apiKeys`** (`server/models/ApiKey.js`) : clés API dédiées signées JWT (`type: 'api'`). `id`, `name`, `description`, `expiresAt`, `lastUsedAt`, `isActive`, `userId`, `createdByUserId`.

### 2.2 Bibliothèques, Dossiers & Contenus
- **`libraries`** (`server/models/Library.js`) : `id`, `name`, `displayOrder`, `icon`, `mediaType` (`'book' | 'podcast'`), `provider` (fournisseur métadonnées par défaut), `settings` (JSON : `coverAspectRatio`, `disableWatcher`, `skipMatchingMediaWithAsin`, `skipMatchingMediaWithIsbn`, `autoScanCronExpression`, `audiobooksOnly`, `hideSingleBookSeries`, `onlyShowLaterBooksInContinueSeries`, `metadataPrecedence[]`, `podcastSearchRegion`, `markAsFinishedTimeRemaining`, `markAsFinishedPercentComplete`, `epubsAllowScriptedContent`), `lastScan`, `lastScanVersion`.
- **`libraryFolders`** (`server/models/LibraryFolder.js`) : relation `1:N` avec `libraries`. `id`, `path`, `libraryId`. Permet plusieurs répertoires racines par bibliothèque.
- **`libraryItems`** (`server/models/LibraryItem.js`) : entité enveloppe de tout élément scanné. `id`, `ino` (inode système pour suivi des déplacements), `path`, `relPath`, `isFile` (livre à fichier unique directement à la racine), `isMissing`, `isInvalid`, `mtime`, `ctime`, `birthtime`, `size`, `libraryFiles` (JSON complet des fichiers détectés incluant `isSupplementary`), `mediaId` + `mediaType` (`'book' | 'podcast'`, relation polymorphe), `libraryId`, `libraryFolderId`, et colonnes dénormalisées indexées/maintenues par triggers (`title`, `titleIgnorePrefix`, `authorNamesFirstLast`, `authorNamesLastFirst`, `extraData`).
- **`books`** (`server/models/Book.js`) : `id`, `title`, `subtitle`, `publishedYear`, `publishedDate`, `publisher`, `description`, `isbn`, `asin`, `language`, `explicit`, `abridged`, `coverPath`, `duration`, `narrators` (JSON), `audioFiles` (JSON `AudioFile[]`), `ebookFile` (JSON `EBookFile`), `chapters` (JSON `{ id, start, end, title }[]`), `tags` (JSON), `genres` (JSON).
- **`podcasts`** (`server/models/Podcast.js`) : `id`, `title`, `author`, `releaseDate`, `feedURL`, `imageURL`, `description`, `itunesPageURL`, `itunesId`, `itunesArtistId`, `language`, `podcastType` (`'episodic' | 'serial'`), `explicit`, `autoDownloadEpisodes`, `autoDownloadSchedule` (cron), `lastEpisodeCheck`, `maxEpisodesToKeep`, `maxNewEpisodesToDownload`, `coverPath`, `tags` (JSON), `genres` (JSON), `extraData` (JSON dont `numFailedEpisodeChecks`).
- **`podcastEpisodes`** (`server/models/PodcastEpisode.js`) : `id`, `index`, `season`, `episode`, `episodeType` (`'full' | 'trailer' | 'bonus'`), `title`, `subtitle`, `description`, `pubDate`, `enclosureURL`, `enclosureSize`, `enclosureType`, `publishedAt`, `audioFile` (JSON `AudioFile`), `chapters` (JSON), `guid`, `podcastId` (FK `podcasts`).

### 2.3 Organisation & Taxonomie
- **`authors`** (`server/models/Author.js`) : scopés par bibliothèque (`libraryId`). `id`, `name`, `lastFirst`, `asin`, `description`, `imagePath`, `libraryId`.
- **`bookAuthors`** (`server/models/BookAuthor.js`) : table de jointure `N:N` (`bookId`, `authorId`).
- **`series`** (`server/models/Series.js`) : scopées par bibliothèque, contrainte unique `(name, libraryId)`. `id`, `name`, `nameIgnorePrefix`, `description`, `libraryId`.
- **`bookSeries`** (`server/models/BookSeries.js`) : table de jointure `N:N` (`bookId`, `seriesId`, `sequence` — chaîne de caractères triée numériquement via `CAST(sequence AS FLOAT)` supportant décimales type `1.5` ou plages).
- **`collections`** (`server/models/Collection.js`) : collections partagées (créées/éditées par admins/updaters, scopées par bibliothèque de livres). `id`, `name`, `description`, `libraryId`.
- **`collectionBooks`** (`server/models/CollectionBook.js`) : jointure ordonnée (`collectionId`, `bookId`, `order`).
- **`playlists`** (`server/models/Playlist.js`) : playlists personnelles privées par utilisateur et par bibliothèque. `id`, `name`, `description`, `userId`, `libraryId`.
- **`playlistMediaItems`** (`server/models/PlaylistMediaItem.js`) : jointure polymorphe ordonnée (`playlistId`, `mediaItemId`, `mediaItemType` `'book' | 'podcastEpisode'`, `order`).

### 2.4 Suivi de Lecture, Appareils & Sessions d'Écoute
- **`mediaProgresses`** (`server/models/MediaProgress.js`) : progression par utilisateur et par média. `id`, `userId`, `mediaItemId`, `mediaItemType` (`'book' | 'podcastEpisode'`), `duration`, `currentTime`, `isFinished`, `hideFromContinueListening`, `ebookLocation` (CFI EPUB ou n° de page PDF/Comic), `ebookProgress` (0–1), `finishedAt`, `extraData` (`libraryItemId`, `podcastId`).
- **`devices`** (`server/models/Device.js`) : empreinte des clients connectés. `id`, `deviceId` (unique), `clientName`, `clientVersion`, `ipAddress`, `userId`, `extraData` (OS, modèle, navigateur via `uaParser`, `sdkVersion`).
- **`playbackSessions`** (`server/models/PlaybackSession.js`) : historique détaillé de chaque session d'écoute. `id`, `mediaItemId`, `mediaItemType` (`'book' | 'podcastEpisode'`), `libraryId`, `displayTitle`, `displayAuthor`, `coverPath`, `duration`, `playMethod` (`0=DIRECTPLAY, 1=DIRECTSTREAM, 2=TRANSCODE, 3=LOCAL`), `mediaPlayer`, `startTime`, `currentTime`, `startedAt`, `timeListening`, `date` (`YYYY-MM-DD`), `dayOfWeek`, `mediaMetadata` (snapshot JSON des auteurs/narrateurs/genres pour préserver les statistiques même après modification/suppression du livre), `userId`, `deviceId`, `extraData`.

### 2.5 Flux RSS, Partages, Paramètres & Fournisseurs Personnalisés
- **`feeds`** (`server/models/Feed.js`) : flux RSS publics générés. `id`, `slug` (unique), `entityType` (`'libraryItem' | 'collection' | 'series' | 'playlist'`), `entityId`, `entityUpdatedAt`, `serverAddress`, `feedURL`, `imageURL`, `siteURL`, `title`, `description`, `author`, `podcastType`, `language`, `ownerName`, `ownerEmail`, `explicit`, `preventIndexing`, `coverPath`, `userId`.
- **`feedEpisodes`** (`server/models/FeedEpisode.js`) : pistes/épisodes exposés dans un flux RSS (`feedId`, `title`, `author`, `description`, `siteURL`, `enclosureURL`, `enclosureType`, `enclosureSize`, `pubDate`, `season`, `episode`, `episodeType`, `duration`, `filePath`, `explicit`).
- **`mediaItemShares`** (`server/models/MediaItemShare.js`) : liens de partage public. `id`, `slug` (unique), `pash` (colonne prévue pour mot de passe, actuellement inutilisée), `mediaItemId`, `mediaItemType` (`'book' | 'podcastEpisode'`), `userId`, `expiresAt`, `isDownloadable`.
- **`customMetadataProviders`** (`server/models/CustomMetadataProvider.js`) : `id`, `name`, `mediaType` (`'book' | 'podcast'`), `url`, `authHeaderValue`, `extraData`.
- **`settings`** (`server/models/Setting.js`) : table clé/valeur JSON stockant `server-settings`, `email-settings` et `notification-settings`.

---

## 3. Formats Médias Supportés & Traitement Fichiers

### 3.1 Extensions Supportées (`server/utils/constants.js`, `client/plugins/constants.js`)
- **Audio (20 extensions)** : `m4b`, `mp3`, `m4a`, `flac`, `opus`, `ogg`, `oga`, `mp4`, `aac`, `wma`, `aiff`, `aif`, `wav`, `webm`, `webma`, `mka`, `awb`, `caf`, `mpg`, `mpeg`.
- **Ebooks & Comics (6 extensions)** : `epub`, `pdf`, `mobi`, `azw3`, `cbr`, `cbz`.
  - Un item peut contenir **un ebook principal** (priorité donnée au `.epub` lors du scan si plusieurs ebooks coexistent) et **un nombre illimité d'ebooks supplémentaires** (`isSupplementary: true` dans `libraryFiles`, basculable depuis l'UI).
- **Images de couverture (4 extensions)** : `png`, `jpg`, `jpeg`, `webp`.
- **Fichiers texte & métadonnées** : `opf`, `abs` (lecture legacy), `xml`, `json` (`metadata.json`, seul format écrit depuis v2.4.5), `txt` (`desc.txt` pour la description, `reader.txt` pour les narrateurs), `nfo`.

### 3.2 Extraction des Métadonnées & Probing
- **Probing Audio (`server/utils/prober.js` & `server/objects/metadata/AudioMetaTags.js`)** :
  - Exécute `ffprobe` pour extraire durée, bitrate (avec calcul de repli si manquant), codec, sample rate, canaux, channel layout, timebase, chapitres embarqués, présence de flux vidéo/image de couverture, et **plus de 37 tags ID3 / MP4 / Vorbis / Audible / OverDrive / MusicBrainz** (`title`, `subtitle`, `album`, `artist`, `album_artist`, `composer` → narrateur, `genre`, `date`/`year`, `comment`, `description`, `publisher`, `copyright`, `grouping`/`SERIES`/`MVNM` + `SERIES-PART`/`MVIN` pour séries/séquences, `ASIN`/`CDEK`, `ISBN`, `language`, `track`, `disc`, `TXXX` personnalisés, `MusicBrainz *`, `OverDrive MediaMarkers`).
  - **Parser OverDrive MediaMarkers (`server/utils/parsers/parseOverdriveMediaMarkers.js`)** : décode le XML propriétaire embarqué dans les MP3 OverDrive/Libby pour reconstruire les chapitres en filtrant automatiquement les sous-chapitres factices `(continued)`.
- **Extraction Ebooks & Comics (`server/utils/parsers/parseEbookMetadata.js`)** :
  - **EPUB (`parseEpubMetadata.js`)** : lit le `META-INF/container.xml` et le fichier `.opf` interne dans l'archive ZIP, extrait titre, auteurs, description, langue, éditeur, ISBN, genres, séries et la couverture déclarée dans le manifeste.
  - **CBZ / CBR (`parseComicMetadata.js` & `parseComicInfoMetadata.js`)** : décompresse ZIP (`nodeStreamZip`) ou RAR (`node-unrar-js`) pour lire `ComicInfo.xml` (`Series`, `Number`, `Summary`) et extraire la première image triée comme couverture.
- **Parsers externes sur disque** :
  - **OPF (`server/utils/parsers/parseOpfMetadata.js`)** : support complet EPUB 2/3 (`dc:title`, `dc:subtitle`, `dc:creator` avec rôles `aut`/`nrt` et `refines` EPUB 3.3, `dc:identifier` `ISBN`/`ASIN`, `dc:subject`, `dc:tag`, `dc:publisher`, `dc:date`, `dc:language`, `dc:description` nettoyé du HTML) + **compatibilité Calibre** (`calibre:series`, `calibre:series_index`, `calibre:user_metadata:#narrators`).
  - **NFO (`server/utils/parsers/parseNfoMetadata.js`)** : parseur clé:valeur pour fichiers `.nfo` (`Title` avec détection `: Subtitle`, `Author`, `Narrator`/`Read By`, `Series Name`, `Position in Series`, `Genre`, `Tags`, `Unabridged`/`Abridged`, `Publisher`, `ASIN`, `ISBN`/`ISBN-10`/`ISBN-13`, `Language`, dates `Copyright`/`Audible.com Release`/`Release Date`, section multi-ligne `Book Description`).
  - **`metadata.json` (`server/utils/generators/abmetadataGenerator.js`, `server/scanner/AbsMetadataFileScanner.js`)** : lecture/écriture structurée JSON de toutes les métadonnées + chapitres (avec rétrocompatibilité des anciens schémas imbriqués `metadata.*` et lecture legacy `metadata.abs`).

### 3.3 Ordonnancement Intelligent des Pistes & Couvertures
- **Smart Track Order (`server/scanner/AudioFileScanner.js` : `runSmartTrackOrder`)** : compare `discNumFromMeta`/`discNumFromFilename` (détecte aussi les sous-dossiers `CD01`/`Disc 2`) et `trackNumFromMeta`/`trackNumFromFilename` (en retirant d'abord titre, auteur, série et année du nom de fichier pour éviter les faux numéros). Possibilité de réordonner manuellement et d'exclure certaines pistes audio (`PATCH /api/items/:id/tracks`, marque `manuallyVerified: true`).
- **Gestion des couvertures (`server/managers/CoverManager.js`, `server/managers/CacheManager.js`)** :
  - Priorité au scan : image dans le dossier (`cover.*` prioritaire sur la première image trouvée) → image embarquée dans un fichier audio (`ffmpeg -map 0:v:0 -frames:v 1`) → couverture extraite de l'ebook (EPUB/CBZ/CBR) → recherche automatique en ligne si `scannerFindCovers` activé.
  - Redimensionnement à la volée et mise en cache disque via `ffmpeg -vf scale=` jusqu'à 4096px en `webp`, `jpeg` ou `png` dans `/metadata/cache/covers` et `/metadata/cache/images`.
  - Options `storeCoverWithItem` (enregistre `cover.*` dans le dossier du livre plutôt que `/metadata/items/<id>`) et `storeMetadataWithItem` (écrit `metadata.json` dans le dossier du livre).

### 3.4 Outils Audio Intégrés (Merge M4B, Embed Metadata, Chapter Editor)
Accessibles aux administrateurs via `/audiobook/:id/manage` et `/audiobook/:id/chapters` (`server/controllers/ToolsController.js`, `server/managers/AbMergeManager.js`, `server/managers/AudioMetadataManager.js`, `server/utils/ffmpegHelpers.js`) :

- **Encodeur / Fusion M4B (`POST /api/tools/item/:id/encode-m4b`, annulation `DELETE`)** :
  - Fusionne des livres multi-pistes (ou ré-encode une piste unique) en un seul fichier `.m4b` via `ffmpeg` (concat + encodage), injecte la couverture, les métadonnées `FFMETADATA1` et les chapitres.
  - **Presets intelligents (`client/components/widgets/EncoderOptionsCard.vue`)** : détecte automatiquement les codecs/bitrates/canaux actuels des pistes ; sélectionne automatiquement `copy` si toutes les pistes sont déjà en AAC homogène, sinon propose `Copy`, `AAC`, `OPUS`, bitrates `32k / 64k / 128k / 192k`, canaux `1 (mono) / 2 (stereo)` + onglet **Avancé** libre pour tout codec/bitrate/canaux FFmpeg.
  - Sauvegarde les pistes originales dans `/metadata/cache/items/<id>/`, désactive temporairement le watcher pendant l'opération, diffuse la progression piste par piste en temps réel via Socket.IO (`track_started`, `track_progress`, `track_finished`, `task_progress`).
- **Injection de Métadonnées dans les fichiers audio (`POST /api/tools/item/:id/embed-metadata` & batch `POST /api/tools/batch/embed-metadata`)** :
  - File d'attente sérialisée (`MAX_CONCURRENT_TASKS = 1` dans `AudioMetadataManager.js`), exécutée entièrement par **`ffmpeg`** (`addCoverAndMetadataToFile`).
  - Écrit les tags `FFMETADATA1` (`title`, `artist`, `album_artist`, `album`, `TIT3`, `genre`, `date`, `comment`, `description`, `composer` pour les narrateurs, `copyright`, `publisher`, `TRACKTOTAL`, `grouping` pour `Série #seq`), la couverture attachée (conversion auto `.webp` → `mjpeg`), et les chapitres (automatique pour fichier unique, optionnel `forceEmbedChapters=1` en multi-fichiers). Force `-id3v2_version 3` sur MP3 et `-f mp4` sur M4B/M4A.
  - Option de sauvegarde des pistes originales (`backup=1`, mémorisée dans `localStorage`) et prévisualisation complète du tableau de tags et chapitres avant lancement (`GET /api/items/:id/metadata-object`).
- **Éditeur de Chapitres avancé (`client/pages/audiobook/_id/chapters.vue`)** :
  - Édition précise au format `HH:MM:SS` (gère 3 chiffres d'heures pour livres > 100h) ou secondes brutes (`showSecondInputs`), boutons `+1s` / `-1s`.
  - **Verrouillage de chapitres** individuel, par plage (`Shift+Clic`) ou global : protège les chapitres verrouillés contre le décalage temporel, la suppression et l'écrasement par lookup externe.
  - **Pré-écoute audio en ligne** sur chaque chapitre avec compteur temps réel : cliquer sur le temps écoulé ajuste instantanément l'horodatage de début du chapitre.
  - **Création en masse par motif** : détecte automatiquement les motifs numérotés (ex. `Chapter 01` avec zéro-padding) pour générer 1 à 50 chapitres d'un coup.
  - **Décalage global (Shift Times)** en +/- secondes, **Génération depuis les pistes audio** en 1 clic, et **Lookup Audnexus/Audible** par ASIN sur les 10 régions Audible avec option *« Remove Audible Branding »*, comparaison de durée totale, mise en évidence des dépassements et choix entre *« Map Chapter Titles Only »* ou *« Apply Chapters »* complet.

---

## 4. Ingestion, Scan, Surveillance & Import

### 4.1 Surveillance Fichiers en Temps Réel (`server/Watcher.js`)
- **Moteur** : bibliothèque **`watcher`** (de Fabio Spampinato, vendorisée dans `server/libs/watcher/`, **pas** `chokidar`), configurée avec `recursive: true`, `renameDetection: true` (`renameTimeout: 2000ms`) et exclusion des fichiers/dossiers cachés (`dotfiles`).
- **Gestion des copies lentes (`waitForFileToAdd`)** : lorsqu'un fichier apparaît, le watcher sonde `mtimeMs` toutes les 3 s (jusqu'à 600 s max) jusqu'à stabilisation de la taille/date avant d'enfiler le scan, évitant d'ingérer des fichiers incomplets.
- **Anti-rebond (debounce)** : regroupe les événements pendant `pendingDelay = 10s` avant de déclencher un scan ciblé uniquement sur les éléments impactés.
- **Exclusions dynamiques** : `ignoreDirs` + délai de grâce de 5 s après téléchargement d'épisode podcast ou encodage M4B pour éviter les doubles scans.
- **Webhook externe pour NAS / SMB / NFS** : `POST /api/watcher/update` (admin) permet à un script externe d'injecter des événements `add` / `unlink` / `rename` lorsqu'inotify ne fonctionne pas sur des montages réseau (`server/controllers/MiscController.js`).
- Désactivable globalement (`scannerDisableWatcher`) ou par bibliothèque (`library.settings.disableWatcher`).

### 4.2 Scanner de Bibliothèques (`server/scanner/`)
- **Scan incrémental vs Force Rescan** : `POST /api/libraries/:id/scan?force=1`. Un scan normal ignore les dossiers/fichiers dont `mtime`/`size`/`ino` n'ont pas changé ; un force rescan (également déclenché automatiquement si `metadataPrecedence` change) re-sonde tout. Annulable à chaud via Socket.IO `cancel_scan`.
- **Scan ciblé & par lots** : scan d'un item unique (`POST /api/items/:id/scan`) ou d'un lot sélectionné (`POST /api/items/batch/scan`).
- **Scan planifié** : expression cron configurable par bibliothèque (`autoScanCronExpression`, géré par `CronManager.js`).
- **Détection de structure de répertoires (`server/utils/scandir.js`, `BookScanner.js`, `PodcastScanner.js`)** :
  - Reconnaît `/Auteur/Série/Titre/`, `/Auteur/Titre/`, `/Titre/`, les fichiers seuls à la racine (`isFile: true`), et regroupe automatiquement les sous-dossiers de disques (`CD01`, `Disc 2`, `Part 1`, etc.) au sein d'un seul livre.
  - **Extraction depuis les noms de dossiers** : `[ASIN]`, `{Narrateurs}`, numéros de série (`Vol. 1 -`, `Book 2 -`, `0.5 -`), année de publication (`YYYY -` ou `(YYYY) -`), et sous-titre optionnel après ` - ` (`scannerParseSubtitle`).
  - Option bibliothèque **`audiobooksOnly`** : ignore les dossiers ne contenant que des ebooks et marque les ebooks présents avec des fichiers audio comme supplémentaires.
- **Précédence des métadonnées configurable** : chaque bibliothèque Book dispose d'un ordre glisser-déposer de 6 sources (`metadataPrecedence` dans `Library.js`) :
  1. `folderStructure`
  2. `audioMetatags`
  3. `nfoFile`
  4. `txtFiles` (`desc.txt`, `reader.txt`)
  5. `opfFile`
  6. `absMetadata` (`metadata.json` / `metadata.abs`)
- **Suivi des déplacements & renommages par Inode (`LibraryScanner.js`)** : utilise 3 algorithmes de réconciliation par inode (`ItemToItemInoMatch`, `ItemToFileInoMatch`, `FileToItemInoMatch`) afin qu'un dossier/fichier déplacé ou renommé conserve son UUID en base, ses métadonnées manuelles, ses collections et la progression de tous les utilisateurs.
- **Gestion des éléments manquants / invalides** : un élément dont les fichiers disparaissent n'est pas détruit immédiatement mais marqué `isMissing: true` (ou `isInvalid: true` si aucun média valide), regroupé dans le filtre *Issues* avec badge compteur dans la barre latérale et purge en masse (`DELETE /api/libraries/:id/issues`).

### 4.3 Import & Upload Web en Masse (`client/pages/upload/index.vue`, `server/controllers/MiscController.js`)
- **Glisser-déposer (Drag & Drop)** de fichiers multiples ou d'arborescences entières de dossiers (`webkitdirectory`, avec repli fichiers uniquement sur iOS).
- Regroupement automatique par dossier en cartes d'items avec saisie/édition de `title`, `author`, `series`, bibliothèque et dossier cible, affichage explicite des fichiers ignorés non supportés.
- **Auto-Fetch Metadata avant upload** : interroge optionnellement le provider sélectionné pour pré-remplir auteur/série/titre avant de placer les fichiers dans la bonne hiérarchie disque.
- **Sécurité & intégrité (`POST /api/upload`, `POST /api/filesystem/pathexists`)** : vérification préalable d'existence de chemin (retourne `409 Conflict` en cas de collision), nettoyage de chemin anti-path-traversal, option `overwrite` (exige `canUpdate` + `canDelete`), rollback atomique en cas d'erreur d'écriture, nettoyage des fichiers temporaires au redémarrage serveur.

---

## 5. Acquisition, Veille & Automatisation (*arr / Recherche / Requêtes)

- **Acquisition livres audio / ebooks (*arr, indexeurs, requêtes utilisateurs) : Non supporté.**
  - Vérifié exhaustivement sur l'ensemble du dépôt (`server/` et `client/`) : aucune intégration native avec Readarr, Sonarr, Radarr, Prowlarr, Jackett, Torznab, Newznab, clients Torrent/Usenet, ni système de requêtes de livres par les utilisateurs.
- **Seule exception native d'automatisation d'acquisition** : **les podcasts** (recherche dans le catalogue iTunes, abonnement RSS/OPML et téléchargement automatique planifié par cron — détaillé en section 11).

---

## 6. Métadonnées & Enrichissement Externe

### 6.1 Fournisseurs Intégrés (`server/providers/`, `server/finders/`)
- **14 fournisseurs intégrés pour les livres (`server/finders/BookFinder.js`)** :
  - **Audible (10 régions)** : `audible` (US `.com`), `audible.ca`, `audible.uk` (`.co.uk`), `audible.au` (`.com.au`), `audible.fr`, `audible.de`, `audible.jp` (`.co.jp`), `audible.it`, `audible.in`, `audible.es` (`server/providers/Audible.js`, enrichis par l'API Audnexus `https://api.audnex.us/books/:asin` dans `server/providers/Audnexus.js` avec throttling singleton `p-throttle` à 1 req/150ms et respect du header HTTP 429 `Retry-After`).
  - **Google Books** (`google`, `server/providers/GoogleBooks.js`).
  - **iTunes** (`itunes`, `server/providers/iTunes.js`).
  - **OpenLibrary** (`openlibrary`, `server/providers/OpenLibrary.js`).
  - **FantLab** (`fantlab`, littérature SFFF russophone, `server/providers/FantLab.js`).
- **Couvertures uniquement** : **AudiobookCovers** (`audiobookcovers` → `api.audiobookcovers.com`, `server/providers/AudiobookCovers.js`), plus les méta-providers **`best`** (`google` + `fantlab` + `audible`) et **`all`** diffusés en parallèle sur WebSocket via `server/managers/CoverSearchManager.js` (timeout 10 s par provider, `AbortController`, événements `search_covers`, `cancel_cover_search`, `cover_search_result`, `cover_search_complete`).
- **Auteurs & Chapitres** : **Audnexus** (`server/providers/Audnexus.js`, `server/finders/AuthorFinder.js`) pour bio, photo et ASIN des auteurs, ainsi que les chapitres horodatés par ASIN/région.
- **Podcasts** : **iTunes Search API** (`server/providers/iTunes.js`, `server/finders/PodcastFinder.js`) avec 31 régions configurables par bibliothèque (`podcastSearchRegion`).
- **Provider inactif découvert dans le code** : `server/providers/MusicBrainz.js` existe dans le dépôt mais n'est importé ni appelé nulle part dans le serveur.

### 6.2 Custom Metadata Providers (Spécification OpenAPI 3.0)
- **Spécification officielle** : `custom-metadata-provider-specification.yaml` + adaptateur `server/providers/CustomProviderAdapter.js` + contrôleur `server/controllers/CustomMetadataProviderController.js` + modèle `CustomMetadataProvider.js`.
- Permet d'ajouter des providers HTTP tiers (ex. Goodreads, Hardcover, Storytel, Graphic Audio, Audioteka, Lubimyczytac, AudioSilo Meta, AudiMeta via projets communautaires recensés dans `audiobookshelf-docs/src/components/CommunityProvidersPage/communityProvidersData.js` comme `abs-agg`, `abs-tract`, `audiosilo-meta`).
- **Contrat API** : `GET <url>/search?query=&author=&isbn=&mediaType=` avec en-tête `Authorization` optionnel stocké en base ; identifiés par `custom-<uuid>` et utilisables dans le Quick Match, Batch Match, Upload Auto-Fetch et recherche de couvertures.

### 6.3 Algorithmes de Matching & Outils de Nettoyage des Métadonnées
- **Intelligence `BookFinder.js`** : génération de candidats titre/auteur nettoyés (suppression automatique des bitrates, `(un)abridged`, `m4b`, numéros d'édition, validation d'auteurs via Audnexus) + **score de confiance pondéré pour Audible** (`0.7 * proximité durée + 0.2 * titre + 0.1 * auteur`) et tri par proximité de durée audio.
- **Quick Match & Batch Match (`server/scanner/Scanner.js`)** :
  - Match unitaire (`POST /api/items/:id/match`), match par lot d'items sélectionnés (`POST /api/items/batch/quickmatch`, modal `BatchQuickMatchModal.vue`), match intégral d'une bibliothèque (`POST /api/libraries/:id/matchall`, en chunks de 100, annulable, respecte `skipMatchingMediaWithAsin` et `skipMatchingMediaWithIsbn`).
  - Option serveur `scannerPreferMatchedMetadata` (écrase ou complète uniquement les champs vides).
  - **Match All Authors** dans l'onglet Auteurs (`client/components/app/BookShelfToolbar.vue` → `POST /api/authors/:id/match` en boucle avec région Audible héritée de la bibliothèque).
- **Utilitaires de gestion globale des métadonnées (`/config/item-metadata-utils`, `MiscController.js`, `LibraryController.js`, `AuthorController.js`)** :
  - Renommer/fusionner/supprimer globalement **Tags** (`POST /api/tags/rename`, `DELETE /api/tags/:tag`) et **Genres** (`POST /api/genres/rename`, `DELETE /api/genres/:genre`).
  - Renommer/supprimer **Narrateurs** par bibliothèque (`PATCH/DELETE /api/libraries/:id/narrators/:narratorId`).
  - **Fusion automatique d'auteurs** lors d'un renommage vers un auteur déjà existant (`PATCH /api/authors/:id`).
  - Recalcul en masse des préfixes de tri ignorés (`PATCH /api/sorting-prefixes`).
  - Suppression massive de tous les fichiers `metadata.json`/`metadata.abs` d'une bibliothèque (`POST /api/libraries/:id/remove-metadata`).

---

## 7. Bibliothèques, Organisation, Collections & Étagères

- **Multi-bibliothèques typées** : deux types distincts **`book`** et **`podcast`**, ordonnables (`POST /api/libraries/order`), dotées de **17 icônes personnalisées** (`database`, `audiobookshelf`, `books-1`, `books-2`, `book-1`, `microphone-1`, `microphone-3`, `radio`, `podcast`, `rss`, `headphones`, `music`, `file-picture`, `rocket`, `power`, `star`, `heart` — `client/store/globals.js`).
- **Multi-dossiers** : chaque bibliothèque peut agréger plusieurs chemins disques (`LibraryFolder`).
- **Paramètres fins par bibliothèque (`client/components/modals/libraries/LibrarySettings.vue`)** :
  - Ratio de couverture (`Standard` 1:1.6 vs `Square` 1:1).
  - Watcher par bibliothèque, `audiobooksOnly`, `skipMatchingMediaWithAsin`, `skipMatchingMediaWithIsbn`, `hideSingleBookSeries`, `onlyShowLaterBooksInContinueSeries`, `epubsAllowScriptedContent`, `podcastSearchRegion`, et seuil automatique de fin de lecture configurable en **temps restant en secondes** (défaut 10s) OU **pourcentage complété** (`markAsFinishedTimeRemaining` / `markAsFinishedPercentComplete`).
- **Collections (`CollectionController.js`)** : regroupements partagés entre tous les utilisateurs d'une bibliothèque Book (visibilité filtrée dynamiquement selon les permissions tags/explicit de chaque utilisateur), ordonnancement manuel des livres par glisser-déposer (`order`), ajout/retrait en lot, exposition possible en **flux RSS public**, et conversion en 1 clic vers une playlist personnelle (`POST /api/playlists/collection/:collectionId`).
- **Playlists utilisateur (`PlaylistController.js`)** : privées par utilisateur et par bibliothèque, supportent les **livres audio** ET les **épisodes de podcasts**, réordonnancement manuel, ajout/retrait en lot ; une playlist vidée de tous ses items est automatiquement supprimée.
- **Séries (`Series.js`, `SeriesController.js`, `seriesFilters.js`)** : support du multi-série par livre avec numéro de séquence flottant/alphanumérique, vue dédiée Séries (triable par nom, nb de livres, date d'ajout, dernier livre ajouté/modifié, durée totale, aléatoire), option **Collapse Series** / **Collapse Sub-Series** dans la grille bibliothèque, marquer toute une série comme terminée/non terminée, masquer/réafficher une série de *Continue Series*, flux RSS de série.
- **Auteurs & Narrateurs** : pages dédiées par auteur (photo, bio nettoyée HTML, ASIN, livres et séries associés, matching Audnexus, fusion au renommage) et vue dédiée **Narrateurs** par bibliothèque (`/library/:library/narrators`).

---

## 8. Navigation, Découverte, Recherche & Filtrage

### 8.1 Étagères Personnalisées de la Page d'Accueil (`LibraryItem.js`, `libraryFilters.js`, `BookShelfCategorized.vue`)
Chargées via `GET /api/libraries/:id/personalized` (limite adaptative 10 à 15 items selon la largeur d'écran) :
- **Bibliothèques Livres** :
  1. `continue-listening` (*Continue Listening* — audiobooks en cours non masqués, triés par dernière mise à jour)
  2. `continue-reading` (*Continue Reading* — ebooks seuls en cours)
  3. `continue-series` (*Continue Series* — séries ayant ≥1 livre terminé, aucun en cours, et ≥1 livre non terminé ; respecte `onlyShowLaterBooksInContinueSeries` et la liste `seriesHideFromContinueListening`)
  4. `recently-added` (*Recently Added* — ajoutés dans les 60 derniers jours)
  5. `recent-series` (*Recent Series* — séries créées dans les 60 derniers jours, respectant `hideSingleBookSeries`)
  6. `discover` (*Discover* — sélection aléatoire optimisée en 3 étapes de livres non commencés, ne montrant que le 1er tome des séries non entamées)
  7. `listen-again` (*Listen Again* — audiobooks terminés)
  8. `read-again` (*Read Again* — ebooks terminés)
  9. `newest-authors` (*Newest Authors* — auteurs créés dans les 60 derniers jours)
- **Bibliothèques Podcasts** : `continue-listening` (épisodes en cours), `newest-episodes` (épisodes ajoutés < 60 jours), `recently-added` (podcasts récents), `listen-again` (épisodes terminés), plus une vue dédiée **Latest Episodes** (`/library/:id/podcast/latest`).

### 8.2 Filtrage Avancé (`LibraryFilterSelect.vue`, `libraryItemsBookFilters.js`, `libraryItemsPodcastFilters.js`, `seriesFilters.js`)
Les valeurs de filtre sont encodées en Base64 dans l'URL (`group.<base64>`) et pré-calculées/mises en cache 30 min via `getFilterData` :
- **Livres (18 groupes)** : Tous, Genres, Tags, Séries (incluant *No Series*), Auteurs, Narrateurs, Éditeurs, **Décennies de publication** (`publishedDecades`), Langues, Progression (`finished`, `in-progress`, `not-started`, `not-finished`), **Champs manquants (`missing`)** sur 14 attributs (`asin`, `isbn`, `authors`, `chapters`, `cover`, `description`, `genres`, `language`, `narrators`, `publishedYear`, `publisher`, `series`, `subtitle`, `tags`), Pistes audio (`none`, `single`, `multi`), Ebooks (`ebook`, `no-ebook`, `supplementary`, `no-supplementary`), Abrégé (`abridged`), Problèmes (`issues`), Flux RSS ouvert (`feed-open`), Contenu explicite (`explicit`), Partage public ouvert (`share-open`, admin).
- **Séries** : Genres, Tags, Auteurs, Narrateurs, Éditeurs, Langues, Progression de série.
- **Podcasts** : Genres, Tags, Langues, Issues, RSS ouvert, Explicit.

### 8.3 Tri Avancé (`LibrarySortSelect.vue`, `BookShelfToolbar.vue`)
- **Livres (14 critères, asc/desc)** : Titre (avec option d'ignorer les préfixes `the`, `a`, `an`, etc.), Auteur Prénom Nom, Auteur Nom Prénom, Année de publication, Date d'ajout, Taille, Durée, Date création fichier (`birthtimeMs`), Date modification fichier (`mtimeMs`), Progression (dernière écoute), Progression (date de début), Progression (date de fin), Séquence (en vue série), Aléatoire (`random`).
- **Podcasts (8 critères)** : Titre, Auteur, Date d'ajout, Taille, Nombre d'épisodes, `birthtimeMs`, `mtimeMs`, Aléatoire.
- **Auteurs (5 critères)** : Prénom Nom, Nom Prénom, Nombre de livres, Date d'ajout, Date de modification.

### 8.4 Recherche Globale & Actions en Lot (Batch)
- **Recherche globale instantanée (`GlobalSearch.vue`, `libraryItemsBookFilters.search`, `libraryItemsPodcastFilters.search`)** : debounce 750ms, recherche SQL Unicode/unaccentée (`libnusqlite3`) simultanément sur **Livres** (titre, sous-titre, ASIN, ISBN), **Podcasts** (titre, auteur, iTunes ID), **Épisodes**, **Auteurs**, **Séries**, **Narrateurs**, **Tags** et **Genres**, avec page dédiée `/library/:id/search?q=...`.
- **Sélection multiple & Actions par lot (`Appbar.vue`, `BookShelfCategorized.vue`, `client/pages/batch/index.vue`)** :
  - Sélection individuelle ou par plage **`Shift+Clic`** (annulable avec `Escape`).
  - Actions directes dans la barre supérieure : **Lire la sélection** (crée une file d'attente lecture), **Marquer terminé / non terminé**, **Ajouter à une collection**, **Éditer en lot** (page `/batch` avec panneau *Map Details* en mode **Overwrite** ou **Append**, bouton *Populate from Existing* depuis tous ou 1 item), **Supprimer en lot** (choix soft delete DB vs hard delete fichiers disque mémorisé), **Quick Match en lot**, **Quick Embed Metadata en lot**, **Re-Scan en lot**, **Téléchargement ZIP en lot** (jusqu'à 40 items).

---

## 9. Lecteur Ebook / PDF / Comics Intégré

Audiobookshelf embarque un lecteur polyvalent (`client/components/readers/Reader.vue`) qui s'ouvre en superposition et **coexiste avec le lecteur audio en bas d'écran** (redimensionnement automatique `-164px` permettant de lire l'ebook tout en écoutant le livre audio). Il gère l'ebook principal (`/api/items/:id/ebook`) ainsi que tout ebook supplémentaire (`/api/items/:id/ebook/:fileId`).

### 9.1 Lecteur EPUB (`client/components/readers/EpubReader.vue` — `epubjs` 0.3.88)
- **Mise en page & Typographie** (persistés dans `localStorage.ereaderSettings`) :
  - 3 thèmes : **Sombre** (`rgb(35,35,35)` / `#fff`), **Sépia** (`rgb(244,236,216)` / `#5b4636`), **Clair** (`#fff` / `#000`).
  - Police : **Serif** ou **Sans-serif**.
  - Échelle de police : `5%` à `300%` (pas de `5`).
  - Interligne (`lineSpacing`) : `100%` à `300%` (pas de `5`).
  - Graisse / contour (`textStroke` via `-webkit-text-stroke`) : `0` à `300` (pas de `5`).
  - Disposition (`spread`) : **Page unique** (`none`) ou **Double page** (`auto`).
- **Navigation & Recherche plein texte** :
  - Tiroir **Table des matières (TOC)** hiérarchique (chapitres et sous-chapitres).
  - **Recherche plein texte intégrée dans tout l'EPUB** : parcourt tous les `spineItems`, convertit chaque occurrence CFI en pourcentage, et regroupe les extraits directement sous leur chapitre/sous-chapitre correspondant.
  - Support des livres **RTL** (sens droite-gauche : inversion automatique des touches fléchées).
  - **Gestes tactiles** (swipe horizontal > 60px en < 1s) et raccourcis clavier (`ArrowLeft`, `ArrowRight`, `Escape`).
- **Sécurité & Synchronisation** :
  - Contrôle par bibliothèque du sandbox JavaScript EPUB (`epubsAllowScriptedContent` → `allowScriptedContent`).
  - Synchronisation serveur de la position **EPUB CFI** (`ebookLocation`) et du pourcentage (`ebookProgress`) via `PATCH /api/me/progress/:libraryItemId` (uniquement pour l'ebook principal).
  - **Cache LRU des localisations EPUB** dans `localStorage` plafonné à **3 Mo** (éviction automatique des livres les plus anciennement consultés).

### 9.2 Lecteur PDF (`client/components/readers/PdfReader.vue` — `@teckel/vue-pdf` 4.3.5)
- Affichage page par page avec zones cliquables gauche/droite, compteur `page / numPages`, zoom avant/arrière (`scale += 0.1` jusqu'au maximum viewport), support des liens internes PDF cliquables (`@link-clicked`), barre de chargement, renouvellement automatique du JWT sur erreur 401.
- Synchronisation serveur de la page courante (`ebookLocation`) et du pourcentage `(page - 1) / numPages`.

### 9.3 Lecteur Comics CBZ / CBR (`client/components/readers/ComicReader.vue` — `libarchive.js` WASM)
- **Extraction 100% côté navigateur** via Web Worker WASM (`/libarchive/worker-bundle.js`), supportant **CBZ (ZIP)** et **CBR (RAR)** y compris les archives contenant des sous-dossiers aplatis automatiquement et tri numérique naturel des images (`.jpg`, `.jpeg`, `.png`, `.webp`).
- Menu déroulant de saut de page, **bouton de téléchargement de la page image courante**, zoom de `10%` à `400%` (défaut `80%`, pas `10%`), défilement molette transmis au travers des zones de navigation.
- **Inspecteur de métadonnées `ComicInfo.xml`** intégré (popover affichant toutes les clés XML extraites de l'archive).
- Synchronisation serveur de la page courante (`ebookLocation` + `ebookProgress`).

### 9.4 Lecteur MOBI / AZW3 (`client/components/readers/MobiReader.vue`)
- Parseur binaire **MOBI / AZW3** pur JavaScript (`client/assets/ebooks/mobi.js` + `htmlParser.js`) injectant le HTML dans une `<iframe>` stylée avec la feuille CSS par défaut de Calibre (`client/assets/ebooks/basic.js`).
- **Limitation assumée** (confirmée dans le code et `audiobookshelf-docs/docs/documentation/libraries/book-library/4.ebooks.md`) : lecture en défilement continu sans pagination, sans réglages de thème/police, sans TOC et **sans sauvegarde de progression**.

---

## 10. Lecteur Audio & Streaming — CŒUR D'AUDIOBOOKSHELF

Le streaming audio est l'épine dorsale d'Audiobookshelf, orchestré côté serveur par `server/managers/PlaybackSessionManager.js`, `server/objects/Stream.js`, `server/routers/HlsRouter.js`, `server/utils/generators/hlsPlaylistGenerator.js`, et côté client par `client/players/PlayerHandler.js`, `LocalAudioPlayer.js`, `CastPlayer.js`, `client/components/app/MediaPlayerContainer.vue`, `client/components/player/PlayerUi.vue` et `PlayerTrackBar.vue`.

### 10.1 Direct Play vs Direct Stream vs Transcode HLS
- **Négociation de lecture (`POST /api/items/:id/play/:episodeId?`)** : le client envoie `deviceInfo`, `supportedMimeTypes` (testés dynamiquement via `audioEl.canPlayType()` sur `audio/flac`, `audio/mpeg`, `audio/mp4`, `audio/ogg`, `audio/aac`, `audio/x-ms-wma`, `audio/x-aiff`, `audio/webm`, `audio/matroska`, `audio/x-matroska`), `mediaPlayer` (`html5` / `chromecast` / mobile), `forceDirectPlay`, `forceTranscode`.
- **Direct Play (`PlayMethod.DIRECTPLAY = 0`)** : choisi si `forceDirectPlay` est vrai OU si toutes les pistes audio ont un `mimeType` supporté par le client (et pas `forceTranscode`).
  - Les pistes sont servies directement via `/api/items/:id/file/:ino` ou `/public/session/:sessionId/track/:index` (avec support `HTTP Range`, MIME types personnalisés pour `.m4b` et déchargement Nginx `X-Accel-Redirect`).
  - **Enchaînement transparent multi-pistes (`LocalAudioPlayer.js`)** : gère le calcul de `startOffset` cumulatif, le changement automatique de piste sur `ended`, le seek inter-pistes et le **basculement automatique vers HLS (`prepare(true)`) en cas d'erreur de décodage HTML5**.
- **Direct Stream (`PlayMethod.DIRECTSTREAM = 1`)** : **défini dans les constantes (`server/utils/constants.js`, `client/plugins/constants.js`) et affiché dans les journaux de session UI, mais jamais instancié par le backend** (les flux remuxés sans ré-encodage utilisent `PlayMethod.TRANSCODE` avec `-c:a copy`).
- **Transcode / Remux HLS (`PlayMethod.TRANSCODE = 2`, `server/objects/Stream.js`, `server/routers/HlsRouter.js`)** :
  - **Playlist VOD pré-générée (`hlsPlaylistGenerator.js`)** : génère immédiatement un manifeste `.m3u8` complet couvrant toute la durée du livre par segments **MPEG-TS de 6 secondes** (`output-%d.ts` ; fMP4 délibérément évité pour compatibilité iOS).
  - **Pipeline FFmpeg (`Stream.js`)** : utilise le démultiplexeur `concat` sur la liste de pistes + `-ss` positionné jusqu'à 30 s avant `startTime` (`maxSeekBackTime`).
  - **Choix automatique du codec** : `-c:a copy` par défaut pour performance maximale, ou ré-encodage forcé en **`aac`** pour les conteneurs/codecs incompatibles HLS TS (`flac`, `opus`, `wma`, `aiff`, `webm`, `awb`, `caf` et codecs `alac`, `ac3`, `eac3`, `opus`), avec **repli automatique vers AAC** si `-c:a copy` échoue sur un `.mp4`/`.m4a`/`.m4b` !
  - **Seek dynamique à la volée (`HlsRouter.js` + `Stream.js`)** : si le lecteur demande un segment `.ts` antérieur à `segmentStartNumber` ou supérieur de plus de 10 segments à `furthestSegmentCreated`, le serveur tue FFmpeg, redémarre le transcodage à la nouvelle position et émet `stream_reset` par Socket.IO. Côté client, `hls.js` est configuré avec une politique de retry HTTP 404 (jusqu'à 8 essais) en attendant que FFmpeg génère le segment, et bascule en lecteur natif `<audio>` sur iOS Safari (`!Hls.isSupported()`).
  - Suivi de progression du transcodage toutes les 2 s via Socket.IO (`stream_open`, `stream_progress` avec plages de segments prêts affichés sur la barre `readyTrack`, `stream_ready`, `stream_error`, `stream_closed`).
- **Lecture Locale / Hors-ligne (`PlayMethod.LOCAL = 3`)** : les apps mobiles créent des sessions locales hors-ligne et les synchronisent au retour réseau via `POST /api/session/local` et `POST /api/session/local-all` avec résolution de conflit par horodatage `updatedAt` (`SessionController.js`).

### 10.2 PlaybackSession, Reprise Cross-Device & Temps Réel Socket.IO
- **Cycle de vie d'une session (`PlaybackSessionManager.js`, `PlayerHandler.js`)** :
  - Création en mémoire + persistance SQLite dès la première synchronisation.
  - **Fréquence de synchronisation web** : 1ère sync après **20 secondes** d'écoute, puis toutes les **10 secondes** (`POST /api/session/:id/sync` envoyant `{ currentTime, timeListened }`). Si l'utilisateur ferme le lecteur avant 20 s, la position n'est pas écrasée accidentellement. Après 4 échecs consécutifs de sync, affiche un toast d'erreur persistant (`ToastProgressIsNotBeingSynced`).
  - Fermeture propre via `POST /api/session/:id/close`. Un cron quotidien à `00:30` ferme automatiquement les sessions restées ouvertes > 36 h, et le nettoyage DB purge les sessions ≤ 3 s d'écoute.
- **Reprise temps réel & détection multi-sessions (`client/layouts/default.vue`, `SocketAuthority.js`)** :
  - Chaque mise à jour de progression émet `user_item_progress_updated` sur toutes les sockets de l'utilisateur (avec `sessionId` et `deviceDescription`).
  - Si un autre appareil met à jour le même livre pendant que le lecteur web est **en pause**, le lecteur web **déplace silencieusement sa tête de lecture (`playback-time-update`)** pour reprendre exactement au bon endroit.
  - Si le lecteur web est **en cours de lecture simultanée**, affiche un avertissement pendant 20 s (*« Another session is open for this item on device ... »*), automatiquement levé dès que l'une des sessions se ferme (`user_session_closed`).

### 10.3 Contrôles de Lecture, File d'Attente, Chromecast & Bookmarks
- **Vitesse de lecture (`PlaybackSpeedControl.vue`, `PlayerUi.vue`)** : plage étendue de **`0.5x` à `10.0x`**, presets rapides (`0.5x`, `1x`, `1.2x`, `1.5x`, `2x`), pas d'incrément configurable (**`0.1`** ou **`0.05`** dans `PlayerSettingsModal.vue`). **Ajustement dynamique des durées** : le temps écoulé, le temps restant, la durée totale et l'infobulle au survol sont automatiquement recalculés selon la vitesse de lecture !
- **Sauts avant / arrière (`PlayerSettingsModal.vue`)** : durées configurables indépendamment pour avant et arrière parmi **`10s`, `15s`, `30s`, `60s`, `2m`, `5m`**.
- **Mode Piste Chapitre (`useChapterTrack`)** : bascule la barre de progression, les marqueurs, le pourcentage et le temps restant entre le livre entier et le chapitre courant (`(Chapitre X / Y)`). La barre de progression (`PlayerTrackBar.vue`) affiche 3 couches distinctes (`readyTrack` transcodé, `bufferTrack` mis en tampon, `playedTrack` lu), les encoches de chapitres (`chapterTicks`) et une infobulle au survol avec horodatage + nom du chapitre.
- **Navigation chapitres (`PlayerUi.vue`)** : liste modale des chapitres, chapitre suivant, chapitre précédent intelligent (revient au début du chapitre actuel si > 3 s écoulées dans le chapitre, sinon au chapitre précédent).
- **Minuterie de mise en veille (`SleepTimerModal.vue`, `MediaPlayerContainer.vue`)** :
  - Presets : `5m`, `15m`, `20m`, `30m`, `45m`, `60m`, `90m`, `2h`.
  - Durée personnalisée libre (min `0.1` minute).
  - Mode **Fin de chapitre (`End of Chapter` / `EoC`)** (détecte le franchissement de frontière de chapitre).
  - Ajustement à chaud pendant le décompte : **`-30m`, `-5m`, `+5m`, `+30m`**, bouton Annuler.
- **Marque-pages audio (`BookmarksModal.vue`, `MeController.js`)** : création d'un bookmark horodaté à la seconde courante avec note personnalisée (date/heure par défaut si vide), édition, suppression, saut instantané (`POST/PATCH/DELETE /api/me/item/:id/bookmark`), un bookmark max par seconde.
- **File d'attente de lecture (`QueueItemsModal.vue`, `MediaPlayerContainer.vue`)** : alimentée depuis une playlist, une série ou une sélection multiple, avec bascule **Auto Play** (persistée dans `localStorage`), suppression d'items de la queue et saut direct à l'item suivant.
- **Intégration Chromecast (`client/plugins/chromecast.js`, `CastPlayer.js`)** :
  - Utilise Google Cast SDK (`cast_sender.js`) et le récepteur dédié Audiobookshelf (`process.env.chromecastReceiver`), activable côté serveur (`chromecastEnabled`, requiert HTTPS).
  - Envoie un message custom (`urn:x-cast:com.audiobookshelf.cast`) chargeant jusqu'à **40 couvertures** de la bibliothèque en fond d'écran d'attente sur la TV.
  - Bascule à chaud entre `LocalAudioPlayer` et `CastPlayer` sans perdre la position courante (Direct Play forcé sur Cast ; codecs supportés : `opus`, `mp3`, `aac`, `flac`, `webma`, `wav`).
- **Media Session API (`MediaPlayerContainer.vue`)** : expose titre, auteur, série, pochette et **`chapterInfo`** aux contrôles OS/écran verrouillé/Bluetooth (`play`, `pause`, `stop`, `seekbackward`, `seekforward`, `seekto`, `previoustrack`, `nexttrack`).
- **Raccourcis clavier lecteur audio (`client/plugins/constants.js`, `default.vue`)** : `Space` (Lecture/Pause), `ArrowRight` / `ArrowLeft` (Saut avant/arrière), `ArrowUp` / `ArrowDown` (Volume +/-10%), `M` (Muet), `L` (Ouvrir les chapitres), `Shift+ArrowUp` / `Shift+ArrowDown` (Vitesse +/-), `Escape` (Fermer plein écran / lecteur).

---

## 11. Gestion Podcasts — CŒUR D'AUDIOBOOKSHELF

Orchestrée par `server/controllers/PodcastController.js`, `server/managers/PodcastManager.js`, `server/managers/CronManager.js`, `server/utils/podcastUtils.js`, `server/utils/parsers/parseOPML.js` et `server/utils/generators/opmlGenerator.js`.

### 11.1 Découverte, Abonnement RSS & OPML
- **Recherche iTunes (`GET /api/search/podcast?term=&country=`)** : recherche dans le répertoire Apple Podcasts/iTunes avec région configurable par bibliothèque (31 pays dans `iTunes.js`/`i18n.js`), détection automatique des podcasts déjà présents dans la bibliothèque (`alreadyInLibrary` via `GET /api/libraries/:id/podcast-titles`).
- **Ajout direct par URL RSS (`POST /api/podcasts/feed`, `POST /api/podcasts`)** : parse le flux XML RSS (gère encodage `ISO-8859-1`, mise à niveau auto HTTP→HTTPS sur erreur de redirection, contournement User-Agent CBC, filtres SSRF, balises `<enclosure>` et fallback `<media:content type="audio/...">`), extrait les chapitres **Podcasting 2.0 (`<podcast:chapters>`)** et **Podlove Simple Chapters (`<psc:chapters>`)**, télécharge la couverture et crée le dossier cible nettoyé sur disque.
- **Import & Export OPML** :
  - **Import (`POST /api/podcasts/opml/parse`, `POST /api/podcasts/opml/create`)** : parse les fichiers `.opml`/`.txt` (`htmlparser2`), affiche une modale de prévisualisation/sélection des flux (`OpmlFeedsModal.vue`) avec choix d'activer l'auto-download, puis crée les podcasts en tâche de fond (`opml-import`).
  - **Export (`GET /api/libraries/:id/opml`)** : génère un fichier OPML 1.0 XML complet de tous les abonnements RSS de la bibliothèque (`opmlGenerator.js`).

### 11.2 Téléchargement Automatique par Cron & Politiques de Rétention
- **Planification Cron mutualisée (`CronManager.js`)** : chaque podcast possède sa propre expression `autoDownloadSchedule` (défaut serveur `0 * * * *`, personnalisable dans `Schedule.vue`). `CronManager` regroupe intelligemment tous les podcasts partageant la même expression cron au sein d'une seule tâche cron pour éviter la prolifération de timers.
- **Contrôles de téléchargement & rétention (`Podcast.js`, `PodcastManager.js`)** :
  - `autoDownloadEpisodes` : active/désactive l'auto-download par podcast.
  - `maxNewEpisodesToDownload` (défaut `3`) : plafond d'épisodes téléchargés lors d'une seule vérification RSS (pour éviter d'aspirer tout le catalogue historique d'un coup).
  - `maxEpisodesToKeep` (défaut `0` = illimité) : politique de rétention glissante ; lorsqu'un nouvel épisode est téléchargé et dépasse le seuil, supprime automatiquement l'épisode le plus ancien (`publishedAt`), son fichier disque, ses entrées de playlists et ses `MediaProgress`.
  - **Circuit-breaker anti-flux morts** : compte les échecs consécutifs (`extraData.numFailedEpisodeChecks`) ; déclenche la notification Apprise `onRSSFeedFailed` puis désactive automatiquement `autoDownloadEpisodes` et déclenche `onRSSFeedDisabled` après `MAX_FAILED_EPISODE_CHECKS` échecs (défaut `24`, configurable par env var).
- **Vérification manuelle à la demande** : `GET /api/podcasts/:id/checknew` (vérifie et télécharge immédiatement les nouveaux épisodes) et `POST /api/podcasts/:id/download-episodes` (sélection manuelle depuis la modale du flux RSS `EpisodeFeed.vue` avec recherche locale, tri asc/desc par `pubDate`, sélection multiple/tout sélectionner et détection des épisodes déjà téléchargés par `guid` ou URL nettoyée des paramètres dynamiques type Patreon en conservant `?id=`).

### 11.3 File de Téléchargement, Tagging Audio & Gestion des Épisodes
- **File sérialisée & Temps réel (`PodcastManager.js`, page `/library/:id/podcast/download-queue`)** : télécharge les épisodes en file d'attente ordonnée, annulation/vidage de la file par bibliothèque (`GET /api/podcasts/:id/clear-queue`), statut temps réel via Socket.IO (`episode_download_queued`, `episode_download_started`, `episode_download_finished`, `episode_added`).
- **Pipeline de téléchargement & tagging automatique** : téléchargement streamé protégé par `ssrf-req-filter` (avec 2 User-Agents de repli `like iTMS`) directement pipé dans **`ffmpeg -c:a copy`** pour injecter les tags podcast ID3/MP4 (`title`, `artist`, `album`, `comment`, `date`, couverture), avec **repli automatique vers un téléchargement brut** si `ffmpeg`/`ffprobe` échoue. Déduplication des noms de fichiers en collision en ajoutant `(<id>)`.
- **Outils d'épisodes** :
  - **Quick Match des épisodes locaux non liés (`POST /api/podcasts/:id/match-episodes`)** : associe des fichiers audio déposés manuellement au flux RSS via recherche floue Fuse.js (`ignoreDiacritics: true`, poids titre `0.7` / sous-titre `0.3` dans `podcastUtils.js`).
  - **Recherche d'épisode dans le flux RSS (`GET /api/podcasts/:id/search-episode`)** : matching par titre (distance de Levenshtein ≤ 6).
  - **Actions en lot sur épisodes** : `POST /api/podcasts/episodes/batch/get`, `batch/update`, `batch/delete` (suppression DB ou DB + disque), `batch/download` (export ZIP).

---

## 12. Suivi de Lecture/Écoute, Statistiques & Social/Journal

### 12.1 Suivi de Progression (`MediaProgress.js`, `MeController.js`)
- Suivi indépendant **audio** (`currentTime`, `duration`) et **ebook** (`ebookLocation`, `ebookProgress`) au sein d'un même livre.
- Marquage automatique comme terminé selon les seuils configurés sur la bibliothèque (`markAsFinishedTimeRemaining` en secondes ou `markAsFinishedPercentComplete` en %).
- Marquage manuel unitaire (`PATCH /api/me/progress/:id/:episodeId?`) ou en masse (`PATCH /api/me/progress/batch/update`), réinitialisation/suppression de progression (`DELETE /api/me/progress/:id`), édition manuelle des dates `finishedAt`/`currentTime`.
- **Masquage sélectif** : retirer un item ou un épisode de *Continue Listening* (`hideFromContinueListening = true` via `GET /api/me/progress/:id/remove-from-continue-listening`) ou masquer une série entière de *Continue Series* (`GET /api/me/series/:id/remove-from-continue-listening` et `readd-to-continue-listening`).

### 12.2 Statistiques Utilisateur, Bibliothèque & "Year in Review"
- **Tableau de bord personnel (`/config/stats`, `GET /api/me/listening-stats`, `StatsController.js`)** :
  - Compteurs globaux : nombre d'items terminés, nombre de jours d'écoute, total minutes écoutées.
  - **Graphique d'écoute sur 7 jours (`DailyListeningChart.vue`)** : courbe journalière + total de la semaine, moyenne quotidienne, record journalier et **série de jours consécutifs (`daysInARow`)** (tolérant : ne casse pas le streak si la session du jour n'a pas encore eu lieu).
  - **Calendrier Heatmap 52 semaines façon GitHub (`Heatmap.vue`)** : 5 niveaux d'intensité verte, infobulle date + temps écouté par jour, compteur de jours écoutés sur les 12 derniers mois.
  - Liste des sessions d'écoute récentes (détail complet par utilisateur ou global admin sur `/config/sessions` et `/config/users/:id/sessions`, avec filtrage par utilisateur, inspecteur de session `ListeningSessionModal.vue` montrant appareil, OS, lecteur, PlayMethod, durée, horodatages, et suppression unitaire ou en lot `POST /api/sessions/batch/delete`).
- **Statistiques de Bibliothèque (`/library/:id/stats`, `GET /api/libraries/:id/stats`, admin)** : total items, total fichiers audio, durée totale, taille totale, **Top 5 Genres** (barres en %), **Top 10 Auteurs** (par nb de livres), **Top 10 Items les plus longs**, **Top 10 Items les plus lourds**.
- **Rétrospective Annuelle *Year in Review* (`YearInReview.vue`, `YearInReviewServer.vue`, `userStats.js`, `adminStats.js`)** :
  - Mise en avant automatiquement en bannière supérieure en **décembre et janvier** (accessible toute l'année en bas de page stats).
  - **Version personnelle (`GET /api/me/stats/year/:year`)** : génère côté client un **visuel PNG 800×800 sur Canvas** avec mosaïque inclinée 5×5 des couvertures écoutées, décliné en **3 variantes commutables** (Variante 0 : Top Narrateur / Top Genre / Top Auteur / Meilleur Mois ; Variante 1 : 5 couvertures de livres terminés ; Variante 2 : Top 3 Auteurs + Top 3 Genres), filtre automatiquement les genres parasites (*« audiobook »*, *« audio book »*), et permet le **partage natif via Web Share API (`navigator.share`)** !
  - **Version serveur Admin (`GET /api/stats/year/:year`)** : statistiques agrégées du serveur (livres/auteurs ajoutés dans l'année, durée/taille ajoutée et totale, sessions totales, Top 3 auteurs/narrateurs/genres écoutés).

### 12.3 Fonctions Sociales / Critiques / Journal
- **Non supporté en natif** : aucun système de notation par étoiles, critiques/avis publics, commentaires communautaires, suivi d'amis ou fil d'activité social entre utilisateurs (les notes sont limitées aux marque-pages privés ; des projets tiers communautaires comme *ShelfBridge* pour Hardcover ou *Squabble Inn* comblent ce besoin — `audiobookshelf-docs/`).

---

## 13. Synchronisation Liseuses, Protocoles & Écosystème Externe

### 13.1 Protocoles Liseuses Standards (OPDS / Kobo / KOReader)
- **OPDS, Kobo Sync, KOReader Sync : Non supportés dans le cœur d'Audiobookshelf** (vérifié dans tout `server/`). La documentation officielle recense des bridges/sidecars communautaires dédiés : `ABS KoSync Bridge` (KOReader), `abs-opds` / `OPDS-ABS` (serveurs OPDS), `Inkshelf` (client léger e-ink), et `Audiobookshelf Calibre Plugin` (`audiobookshelf-docs/docs/documentation/community/community-projects.md`).

### 13.2 Send-to-Ereader par Email SMTP (`EmailManager.js`, `EmailSettings.js`, `EmailController.js`)
- Envoi de l'ebook principal d'un livre en pièce jointe email (ex. vers Kindle `@kindle.com`, PocketBook, etc.) via **Nodemailer** (`POST /api/emails/send-ebook-to-device`).
- **Configuration SMTP admin (`/config/email`)** : `host`, `port`, `secure` (TLS), `rejectUnauthorized`, `user`, `pass`, `fromAddress`, `testAddress` + bouton de test (`POST /api/emails/test`).
- **Gestion hybride des appareils** :
  - L'admin configure des liseuses partagées avec règles de visibilité (`adminOrUp`, `userOrUp`, `guestOrUp`, ou `specificUsers`).
  - **Self-service utilisateur (`POST /api/me/ereader-devices`, `client/pages/account.vue`)** : tout utilisateur disposant de la permission `createEreader` peut gérer ses propres adresses de liseuses depuis sa page Compte (notifications temps réel Socket.IO `ereader-devices-updated`).

### 13.3 Flux RSS Publics Ouverts (`Feed.js`, `RssFeedManager.js`, `RSSFeedController.js`)
- Permet d'exposer n'importe quel **Audiobook**, **Podcast**, **Collection** ou **Série** (et le schéma DB prévoit également `playlist`) en tant que **flux RSS compatible Podcast** accessible sans authentification sur `/feed/:slug` (avec couverture `/feed/:slug/cover*` et médias `/feed/:slug/item/:episodeId/*`) afin de l'écouter dans n'importe quelle app podcast (Apple Podcasts, Pocket Casts, AntennaPod, Overcast, etc.).
- **Conformité standards** : génère les namespaces `itunes:`, `podcast:` (Podcasting 2.0) et `googleplay:`, avec options `slug` personnalisé, `preventIndexing` (`itunes:block` / `googleplay:block`), `ownerName`, `ownerEmail`.
- **Reconstruire à la volée & astuces métier** : détecte automatiquement l'obsolescence (`entityUpdatedAt`) et régénère le XML paresseusement au `GET` ; utilise les titres de chapitres si les offsets des pistes correspondent à moins d'1 s près ; décale `pubDate` de +1 minute par piste pour garantir le bon ordre dans les lecteurs podcasts.

### 13.4 Partages Publics Temporaires ou Permanents (`ShareManager.js`, `ShareController.js`, `PublicRouter.js`, `client/pages/share/_slug.vue`)
- Un administrateur peut créer un lien public `/share/:slug` pour un livre audio (`POST /api/share/mediaitem`) avec **slug personnalisé** (10 caractères aléatoires par défaut), **expiration** (minutes/heures/jours programmée via `LongTimeout` ou permanent), et bascule **`isDownloadable`** (téléchargement fichier unique ou ZIP via `/public/share/:slug/download`).
- **Page lecteur autonome (`/share/:slug`)** : sans compte requis, adapte le fond dégradé à la couleur dominante de la couverture via **`FastAverageColor`**, embarque le lecteur HTML5 complet (chapitres, vitesse, raccourcis clavier, Media Session API), supporte le **deep-linking temporel `?t=<secondes>`**, et mémorise la progression du visiteur via un cookie de session (`share_session_id`, 30 jours) adossé à une `PlaybackSession` en mémoire (`Abs Web Share`, purgée après 24 h d'inactivité) synchronisée toutes les 30 s (`PATCH /public/share/:slug/progress`).
- *Note d'inspection code* : la colonne `pash` existe dans le modèle `MediaItemShare.js` et est purgée avant envoi client, mais la protection par mot de passe des partages n'est pas encore implémentée.

### 13.5 API REST, Socket.IO & Écosystème Mobile Officiel / Tiers
- **API REST complète (`/api/*`) + Socket.IO** consommée par :
  - **Apps mobiles officielles Android & iOS** (`audiobookshelf-app`, Capacitor/Nuxt) : profils de connexion multiples, téléchargements hors-ligne + **Shared Storage** Android, **Listen History** local (journal `Play`/`Pause`/`Save`/`Seek`/`Sync` avec restauration de position en 1 tap — `audiobookshelf-docs/docs/documentation/mobile-apps/`), Android Auto, CarPlay, synchronisation de sessions locales (`POST /api/session/local-all`).
  - **26+ clients communautaires recensés** (`audiobookshelf-docs/src/components/CommunityAppsPage/communityAppsData.js`) : *plappa* (iOS), *Still* (iOS/watchOS/macOS), *SoundLeaf*, *yaabsa* (multi-OS + EPUB3 Media Overlays), *Lissen* (Android/Android Auto), *AudioBooth*, *Absorb*, *Auribook* / *WatchAmp* (Apple Watch autonome), *Voca*, *Tonspur*, *JustRead*, *absigami* (KDE Linux), *Audiobooklet* (Linux mobile), *TomeShelf*, *abs-cli*, etc. — la plupart tirant parti du support OIDC mobile redirect URI ou des API Keys d'Audiobookshelf.

---

## 14. Utilisateurs, Authentification, Permissions & Sécurité

### 14.1 Rôles & Gestion des Utilisateurs (`User.js`, `UserController.js`)
- **4 types de comptes** :
  - `root` : super-administrateur unique créé lors de l'initialisation (`/init`), impossible à supprimer ou rétrograder, peut initialement ne pas avoir de mot de passe (`pash: null`).
  - `admin` : accès complet à la configuration serveur, bibliothèques, utilisateurs (sauf modification/suppression/déconnexion OIDC de `root`), outils audio, backups, logs, flux RSS, partages, clés API.
  - `user` : utilisateur standard soumis aux permissions granulaires.
  - `guest` : compte invité restreint (ne peut pas changer son mot de passe ni consulter ses sessions d'authentification).
- Flags de contrôle : `isActive` (compte activé/désactivé), `isLocked` (verrouillage du changement de mot de passe/profil). Présence en ligne temps réel (`GET /api/users/online` + Socket.IO `user_online`, `user_offline`, `user_stream_update`).

### 14.2 Méthodes d'Authentification (`server/Auth.js`, `LocalAuthStrategy.js`, `OidcAuthStrategy.js`, `TokenManager.js`)
- **Authentification Locale** : Passport Local + **bcrypt** (coût 8), message personnalisé en texte riche (Trix WYSIWYG nettoyé HTML) affichable sur l'écran de connexion (`authLoginCustomMessage`).
- **OpenID Connect (OIDC) complet (`/config/authentication`, `OidcAuthStrategy.js`)** :
  - Flux **PKCE S256** pour Web (`/auth/openid/callback`) ET Mobile (`/auth/openid/mobile-redirect`).
  - Bouton **Auto-populate** interrogeant `/.well-known/openid-configuration` (`/auth/openid/config?issuer=`) pour remplir automatiquement Issuer, Authorize, Token, Userinfo, JWKS, Logout et liste des algorithmes de signature supportés.
  - **Whitelist d'URI de redirection mobile** (`authOpenIDMobileRedirectURIs`, défaut `audiobookshelf://oauth`, supporte d'autres apps comme `plappa://oauth` ou wildcard `*` exclusif).
  - **Support sous-dossier** (`authOpenIDSubfolderForRedirectURLs`), texte de bouton personnalisé, **Auto-Launch** (redirection SSO immédiate), **Auto-Register** (provisionnement à la volée), liaison avec comptes existants par `email` ou `username` (`authOpenIDMatchExistingBy`), déliaison admin (`PATCH /api/users/:id/openid-unlink`).
  - **Mapping dynamique des rôles & permissions via Claims OIDC** :
    - `authOpenIDGroupClaim` (ex. `groups`) : synchronise automatiquement le rôle (`admin` / `user` / `guest`).
    - `authOpenIDAdvancedPermsClaim` (ex. `abspermissions`) : objet JSON dans le token OIDC mappant dynamiquement les **11 permissions granulaires**, les bibliothèques autorisées et les restrictions de tags à chaque connexion !
  - **RP-Initiated Logout** : redirige vers `end_session_endpoint` lors de la déconnexion si configuré.
- **Sessions JWT modernes & Rotation sécurisée (`TokenManager.js`, `Session.js`)** :
  - **Access Token** courte durée (`ACCESS_TOKEN_EXPIRY`, défaut 1 h) + **Refresh Token** longue durée (`REFRESH_TOKEN_EXPIRY`, défaut 30 j, stocké en cookie `HttpOnly` sur le Web ou transmis via en-tête `x-refresh-token` sur mobile).
  - **Rotation avec fenêtre de grâce de 10 min (`REFRESH_TOKEN_GRACE_PERIOD`, `lastRefreshToken`)** : évite de déconnecter un client mobile lorsque deux requêtes concurrentes rafraîchissent le token simultanément.
  - **Self-service sessions (`/account`, `GET/DELETE /api/me/sessions`)** : affiche tous les appareils connectés (OS/navigateur parsés via `uaParser`, IP, dernière activité, indicateur session courante), révocation individuelle ou globale (`POST /logout?allDevices=1`). Tout changement de mot de passe ou de nom d'utilisateur invalide automatiquement toutes les autres sessions JWT.
  - Rétrocompatibilité maintenue avec les anciens tokens JWT permanents (`isOldToken`).
- **Clés API (`ApiKey.js`, `ApiKeyController.js`, `/config/api-keys`)** : jetons JWT typés `type: 'api'` créés par un admin et liés à un utilisateur spécifique (héritant de ses permissions), avec nom, description, date d'expiration optionnelle, activation/désactivation à chaud, suivi `lastUsedAt`, désactivation automatique à expiration ; la clé brute n'est affichée qu'une seule fois à la création.

### 14.3 Permissions Granulaires & Durcissement Sécurité
- **11 contrôles d'accès par utilisateur (`User.js`)** :
  - Actions : `download`, `upload`, `delete`, `update`, `createEreader`.
  - Filtrage contenu : `accessExplicitContent`, `accessAllLibraries` + `librariesAccessible[]`, `accessAllTags` + `itemTagsSelected[]` + **`selectedTagsNotAccessible`** (permet de basculer entre mode **Liste blanche / Allowlist** et mode **Liste noire / Denylist** ! Appliqué directement dans toutes les requêtes SQL `json_each(tags)` des livres, séries, auteurs, podcasts, recherches et collections).
- **Sécurité HTTP & Défense en profondeur (`server/Server.js`, `rateLimiterFactory.js`)** :
  - Rate limiting sur `/login` et `/api/me/password` via `express-rate-limit` (40 échecs / 10 min par défaut, configurable via `RATE_LIMIT_AUTH_*`).
  - En-têtes `Referrer-Policy: no-referrer` et `Content-Security-Policy: frame-ancestors 'self'` (levable via `allowIframe` ou `ALLOW_IFRAME=1`).
  - **Protection SSRF (`ssrf-req-filter`)** sur les téléchargements RSS, couvertures et requêtes sortantes (ajustable via `SSRF_REQUEST_FILTER_WHITELIST` ou `DISABLE_SSRF_REQUEST_FILTER`).
  - **CORS maîtrisé** : liste `allowedOrigins` configurable en UI + autorisation ciblée de `capacitor://localhost` / `http://localhost` pour les apps mobiles.
  - Validation same-origin du callback OIDC et nettoyage HTML strict (`sanitizeHtml`) sur descriptions, biographies d'auteurs, messages de connexion et noms de playlists.

---

## 15. Notifications, Tâches de Fond & Automatisation Système

### 15.1 Moteur de Notifications Apprise (`NotificationManager.js`, `NotificationController.js`, `server/utils/notifications.js`, `NotificationSettings.js`)
- Intégration native avec une instance **Apprise API** (`appriseType: 'api'`, URL d'API Apprise + URLs de destination par notification : Discord, Telegram, Gotify, Ntfy, Slack, Email, Pushover, Home Assistant, etc.).
- **6 événements supportés** :
  1. `onPodcastEpisodeDownloaded` (variables : `libraryItemId`, `libraryId`, `podcastTitle`, `podcastAuthor`, `podcastDescription`, `podcastGenres`, `episodeTitle`, `episodeSubtitle`, `episodeDescription`, `libraryName`, `episodeId`, `mediaTags`)
  2. `onBackupCompleted` (variables : `completionTime`, `backupPath`, `backupSize`, `backupCount`, `removedCount`)
  3. `onBackupFailed` (variables : `errorMsg`)
  4. `onRSSFeedFailed` (variables : `podcastTitle`, `podcastId`, `feedUrl`, `errorCount`, `libraryName`)
  5. `onRSSFeedDisabled` (variables : `podcastTitle`, `podcastId`, `feedUrl`, `errorCount`, `libraryName`)
  6. `onTest` (variables : `version`)
- **Templates personnalisables** : titre et corps utilisant des variables `{{variable}}`, filtrage optionnel par bibliothèque, choix du type Apprise (`info`, `success`, `warning`, `failure`), bouton de test par notification (`GET /api/notifications/:id/test`) et test d'événement global (`GET /api/notifications/test?fail=1`).
- **Résilience** : file d'attente bornée (`maxNotificationQueue: 20`, délai `notificationDelay: 1000ms` entre envois) et **désactivation automatique** d'une règle après `maxFailedAttempts: 5` échecs consécutifs.

### 15.2 Tâches Cron & Orchestrateur de Tâches (`CronManager.js`, `BackupManager.js`, `TaskManager.js`)
- **Tâches Cron système** :
  - **`30 0 * * *` (00h30 quotidien)** : fermeture des sessions de lecture ouvertes > 36 h, purge des sessions JWT expirées et désactivation des clés API expirées.
  - **Auto-scan par bibliothèque** : cron individuel `library.settings.autoScanCronExpression`.
  - **Auto-download podcasts** : crons mutualisés par expression `podcast.autoDownloadSchedule`.
  - **Sauvegardes planifiées** : cron global `serverSettings.backupSchedule`.
- **Gestionnaire de tâches temps réel (`TaskManager.js`, `GET /api/tasks?include=queue`)** : suit et diffuse sur Socket.IO (`task_started`, `task_finished`, `task_progress`, `metadata_embed_queue_update`, `track_started/progress/finished`) l'état des scans de bibliothèques, `library-match-all`, `embed-metadata`, `encode-m4b`, `opml-import`, etc., affiché dans le widget de notifications de l'Appbar (`NotificationWidget.vue`).

---

## 16. Administration, Configuration, Sauvegardes & Observabilité

### 16.1 Paramètres Serveur Exhaustifs (`ServerSettings.js`, `/config`)
12 sections d'administration dédiées dans `ConfigSideNav.vue` : Settings, Libraries, Users, API Keys, Listening Sessions, Backups, Logs, Notifications, Email, Item Metadata Utils, RSS Feeds, Authentication (+ Library Stats & Your Stats).
Réglages persistés dans `ServerSettings.js` :
- Stockage : `storeCoverWithItem`, `storeMetadataWithItem`, `backupPath` (surchargé si `BACKUP_PATH` défini), `backupSchedule`, `backupsToKeep` (défaut 2), `maxBackupSize` (défaut 1 Go).
- Scanner : `scannerFindCovers`, `scannerCoverProvider` (`google`), `scannerParseSubtitle`, `scannerPreferMatchedMetadata`, `scannerDisableWatcher`.
- Tri & Affichage : `sortingIgnorePrefix`, `sortingPrefixes` (`['the', 'a']`), `homeBookshelfView` / `bookshelfView` (`STANDARD` étagère bois vs `DETAIL` vue plane moderne), `dateFormat` (6 formats), `timeFormat` (12h `h:mma` / 24h `HH:mm`), `language` par défaut du serveur.
- Client & Sécurité : `chromecastEnabled`, `allowIframe`, `allowedOrigins[]` (CORS), `rateLimitLoginRequests`, `rateLimitLoginWindow`, `logLevel`, `loggerDailyLogsToKeep` (défaut 7), `loggerScannerLogsToKeep` (défaut 2), `podcastEpisodeSchedule` (`0 * * * *`), et tous les paramètres `auth*` (Local + OIDC).

### 16.2 Sauvegardes & Restauration à Chaud (`BackupManager.js`, `BackupController.js`, `/config/backups`)
- **Sauvegarde en ligne SQLite** : utilise l'API native `db.backup()` de `sqlite3` (sans verrouiller durablement la base), puis compresse en **ZIP niveau 9** avec extension `.audiobookshelf` contenant `absdatabase.sqlite`, `metadata-items/`, `metadata-authors/` et un manifeste `details` (version serveur, taille, chemin, date). *(Note : les fichiers audio/ebooks des bibliothèques ne sont pas inclus dans la sauvegarde.)*
- **Automatisation & Garde-fous** : planification par cron (`backupSchedule`), rétention automatique (`backupsToKeep`), garde-fou de taille maximale (`maxBackupSize` en Go).
- **Opérations UI/API** : création manuelle (`POST /api/backups`), téléchargement (`GET /api/backups/:id/download`), upload d'une archive externe (`POST /api/backups/upload`), suppression (`DELETE /api/backups/:id`) et **restauration à chaud (`GET /api/backups/:id/apply`)** qui extrait l'archive, remplace `absdatabase.sqlite`, reconnecte Sequelize, vide tous les caches, et émet `backup_applied` sur Socket.IO pour forcer le rechargement de tous les clients connectés !

### 16.3 Observabilité, Logs & Maintenance Cache (`Logger.js`, `LogManager.js`, `CacheController.js`)
- **Journaux multi-fichiers** :
  - Logs quotidiens rotatifs dans `/metadata/logs/daily/YYYY-MM-DD.txt` (rétention `loggerDailyLogsToKeep`).
  - Logs dédiés par scan de bibliothèque dans `/metadata/logs/scans/` (rétention `loggerScannerLogsToKeep`).
  - Journal de crash fatal `/metadata/logs/crash_logs.txt`.
- **Console de logs temps réel dans l'UI (`/config/log`)** : charge les 5000 dernières lignes via `GET /api/logger-data` puis s'abonne en temps réel via Socket.IO `set_log_listener` avec filtrage dynamique par **7 niveaux** (`LogLevel` : `0=TRACE`, `1=DEBUG`, `2=INFO`, `3=WARN`, `4=ERROR`, `5=FATAL`, `6=NOTE`).
- **Purge des caches (`/config`, `CacheController.js`)** : distinction entre **Purger tout le cache** (`POST /api/cache/purge` : couvertures redimensionnées + cache items) et **Purger le cache d'items** (`POST /api/cache/items/purge` : sauvegardes originales issues des outils M4B/Embed Metadata dans `/metadata/cache/items/`).
- **Endpoints de santé** : `GET /healthcheck`, `GET /ping`, `GET /status` (retourne version, état d'initialisation, méthode d'auth, langue serveur).

---

## 17. Expérience Utilisateur, UI/UX, Internationalisation & Accessibilité

- **Interface & Responsive (`client/`)** :
  - Mode sombre natif à contraste élevé avec **deux modes d'affichage d'étagères** configurables indépendamment pour l'Accueil et la Bibliothèque : **Étagère bois classique (`STANDARD`)** vs **Grille détaillée moderne (`DETAIL`)**.
  - **Widget dynamique de taille de couvertures** (`CoverSizeWidget.vue`, flottant en bas à droite, mémorisé dans `userSettings.bookshelfCoverSize`, adaptant dynamiquement la taille typographique via `sizeMultiplier`).
  - Affichage/masquage des sous-titres sur les cartes, regroupement des séries (*Collapse Series* / *Collapse Sub-Series*).
  - Navigation bureau par barre latérale verticale (`SideRail.vue`) + barre de navigation mobile dédiée en haut de `BookShelfToolbar.vue` + tiroir latéral responsive sur `/config`.
- **PWA (`client/nuxt.config.js`)** : manifeste Web App standalone (`name: 'audiobookshelf'`, `theme_color: '#232323'`, icônes vectorielles/PNG) ; le service worker offline Workbox est volontairement désactivé (`workbox: { enabled: false }`).
- **Internationalisation (`client/plugins/i18n.js`, `client/strings/`)** :
  - **33 langues actives** sélectionnables dans l'UI (niveau serveur par défaut + surcharge individuelle par utilisateur sur `/account` stockée dans `localStorage.lang`, formatage localisé des nombres via `Intl.NumberFormat` et des dates via `date-fns`) : Arabe, Biélorusse, Bulgare, Bengali, Catalan, Tchèque, Danois, Allemand, Anglais (US), Espagnol, Estonien, Finnois, Français, Hébreu, Croate, Italien, Japonais, Lituanien, Hongrois, Coréen, Néerlandais, Norvégien, Polonais, Portugais (Brésil), Russe, Slovaque, Slovène, Suédois, Turc, Ukrainien, Vietnamien, Chinois simplifié, Chinois traditionnel.
  - **10 fichiers de traduction additionnels** présents dans `client/strings/` (soit **43 fichiers JSON** au total) non encore activés dans `languageCodeMap` (`el`, `eu`, `fa`, `gu`, `hi`, `is`, `lv`, `ro`, `ta`, `uz`).
- **Préférences locales utilisateur (`client/store/user.js`)** : 17 préférences persistées dans `localStorage.userSettings` (tris/filtres livres, séries et auteurs, vitesse de lecture & pas d'incrément, sauts avant/arrière, mode piste chapitre, taille couvertures, sous-titres, collapse series/subseries) + préférences lecteur EPUB et options d'encodage.
- **Raccourcis clavier globaux (`client/layouts/default.vue`, `client/plugins/constants.js`)** : désactivés automatiquement lorsqu'un champ texte/éditeur (`input`, `select`, `button`, `textarea`, `trix-editor`) a le focus ; routage prioritaire : Modale (`ArrowLeft/Right`, `Escape`) → EReader (`ArrowLeft/Right`, `Escape`) → Annulation sélection batch (`Escape`) → Lecteur Audio (`Space`, `ArrowLeft/Right/Up/Down`, `Shift+ArrowUp/Down`, `M`, `L`, `Escape`).
- **Accessibilité** : attributs ARIA (`role="toolbar"`, `role="navigation"`, `role="menu"`, `role="listbox"`, `role="search"`, `aria-label`, `aria-haspopup`, `aria-expanded`), mise à jour dynamique de `document.documentElement.lang`, vérificateur de mise à jour GitHub intégré avec visionneuse de changelog (`ChangelogViewModal.vue`).

---

## 18. Particularités Uniques & Fonctionnalités "Pépites" / Cachées dans le Code

L'inspection complète du code source révèle de nombreuses pépites d'ingénierie peu documentées ou surprenantes :

1. **Disparition totale du binaire `tone`** : contrairement à d'anciennes documentations ou idées reçues, le binaire `tone` a été intégralement éliminé du code source ; tout l'embedding de métadonnées, pochettes et chapitres repose désormais uniquement sur `ffmpeg` (`server/utils/ffmpegHelpers.js`).
2. **Migrations SQLite réversibles (Downgrade automatique !)** : `server/managers/MigrationManager.js` recopie les scripts de migration dans `/config/migrations/` et supporte les **migrations `down` automatiques** en cas de retour vers une version antérieure du serveur, avec sauvegarde préalable `absdatabase.backup.sqlite` et isolation `absdatabase.failed.sqlite` en cas d'échec.
3. **Recherche Unicode intelligente `unaccent()` (`server/Database.js`)** : grâce à l'extension C `libnusqlite3`, `TextSearchQuery` adapte son comportement dynamiquement : si la requête utilisateur contient des accents, la recherche reste sensible aux accents ; si elle n'en contient pas, elle applique `unaccent()` des deux côtés pour retrouver les titres accentués.
4. **Détection de chapitres OverDrive MediaMarkers (`parseOverdriveMediaMarkers.js`)** : décode nativement le XML propriétaire embarqué dans les MP3 issus de bibliothèques publiques OverDrive/Libby et filtre automatiquement les marqueurs redondants `(continued)`.
5. **Webhook Watcher externe (`POST /api/watcher/update`)** : permet aux déploiements sur NAS / SMB / NFS (où inotify ne propage pas les événements) de notifier chirurgicalement Audiobookshelf d'un ajout, d'une suppression ou d'un renommage sans lancer un scan complet.
6. **Support natif Socket Unix & Nginx `X-Accel-Redirect`** : `HOST=unix/path/to.sock` et `USE_X_ACCEL=1` (`server/Server.js`) permettent une intégration reverse-proxy ultra-performante rarement mise en avant.
7. **Invalidation chirurgicale du cache API (`ApiCacheManager.js`)** : ignore délibérément les mutations des tables à forte écriture (`session`, `mediaProgress`, `playbackSession`, `device`) pour garder le cache catalogue chaud même avec de nombreux auditeurs simultanés.
8. **Rotation de Refresh Token avec délai de grâce de 10 min (`TokenManager.js`)** : conserve `lastRefreshToken` + `lastRefreshTokenExpiresAt` en base afin d'absorber les requêtes concurrentes des apps mobiles sur réseau instable sans provoquer de déconnexion brutale.
9. **Double écoute / lecture simultanée & synchronisation silencieuse (`Reader.vue`, `default.vue`)** : le lecteur d'ebook redimensionne automatiquement son viewport au-dessus du lecteur audio pour lire et écouter en parallèle ; et sur multi-appareils, un lecteur audio en pause suit silencieusement l'avancement d'un autre appareil en temps réel via Socket.IO.
10. **Pépites de l'éditeur de chapitres (`chapters.vue`)** : clic sur le chronomètre de pré-écoute pour recalibrer instantanément le début du chapitre, verrouillage par plage `Shift+Clic`, génération en masse par motif avec détection automatique du zéro-padding, et stripping du branding Audible.
11. **Year in Review sur Canvas 800×800 avec Web Share API (`YearInReview.vue`)** : génère côté client 3 cartes graphiques partageables nativement (y compris une mosaïque inclinée des 25 couvertures) tout en filtrant les faux genres « audiobook ».
12. **Lecteur de Comics WASM + Lecteur MOBI/AZW3 embarqués (`ComicReader.vue`, `MobiReader.vue`)** : décompression RAR/ZIP (CBR/CBZ) et parsing binaire MOBI/AZW3 effectués intégralement dans le navigateur, avec inspecteur `ComicInfo.xml` et téléchargement d'une page individuelle.
13. **Fond d'écran Chromecast dynamique (`chromecast.js`) & Ambiance de partage public (`share/_slug.vue`)** : envoie 40 couvertures au récepteur Cast pour un économiseur d'écran personnalisé, et extrait la couleur moyenne de la pochette (`FastAverageColor`) sur la page de partage public `/share/:slug`.
14. **Réécriture Frontend React/Next.js déjà câblée côté serveur (`REACT_CLIENT_PATH`)** : le serveur est déjà prêt à basculer hors de Nuxt 2 (client Vue gelé) vers le futur frontend React/Next.js via une simple variable d'environnement.
15. **Éléments dormants / réservés repérés dans le code** :
    - `server/providers/MusicBrainz.js` : provider présent mais non branché.
    - `PlayMethod.DIRECTSTREAM = 1` : constante définie côté serveur/client mais jamais produite.
    - `MediaItemShare.pash` : colonne SQLite prévue pour les partages protégés par mot de passe, purgée des réponses et non exposée en UI.
    - `Feed.entityType = 'playlist'` : prévu dans les hooks Sequelize du modèle `Feed.js`, non encore exposé dans `RSSFeedController.js`.
    - 10 fichiers de traduction communautaires dans `client/strings/` non encore référencés dans `i18n.js`.
