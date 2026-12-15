# Analyse Exhaustive de Grimmory (`grimmory-tools/grimmory`)

> **Sources inspectées** :
> - Code source : dépôt `grimmory-tools/grimmory` (branche `develop`, commit `c9317e4` — 955 fichiers Java backend, 68 contrôleurs REST, 64 entités JPA, 150 migrations Flyway, frontend Angular 22 complet).
> - Documentation officielle : dépôt `grimmory-tools/grimmory-docs` (commit `2a0f2bc`, docs v3.6.0 — 56 pages MDX) et `docs/*.md` interne au dépôt.
> - **Note historique** : Grimmory est le rebrand/successeur direct de **BookLore** (les packages Java restent `org.booklore.*`, la classe principale `org.booklore.BookloreApplication`, certaines variables d'environnement conservent un fallback `BOOKLORE_PORT`, et l'interface migre progressivement de l'ancien UI BookLore/Optimus UI vers le nouveau design system Grimmory/Angular Aria/Tailwind).
> - **Pertinence directe pour Yolk** : Grimmory tourne sur **Java 25 + Spring Boot 4.2 + Hibernate 7.4 + Jackson 3**, une stack backend quasi identique à celle prévue pour Yolk (Spring Java 25 + Vue.js + SQLite). Ses choix d'architecture (Virtual Threads, PDFium natif/WASM, `epubs` streamés fichier par fichier, SSRF Spring Boot 4, Kobo span-map, FFM/JNI, tuning JVM Shenandoah + Compact Object Headers) sont annotés comme enseignements techniques tout au long du rapport.

---

## 1. Identité, Stack Technique & Architecture Runtime

### Identité du projet
- **Nom** : Grimmory (`grimmory.org`, `grimmory-tools/grimmory`).
- **Positionnement** : Bibliothèque numérique multi-utilisateurs auto-hébergée orientée lecture sérieuse : ebooks, PDF, comics/mangas, livres audio **et livres physiques**, avec lecteurs/lecteur audio intégrés, étagères dynamiques (Magic Shelves), enrichissement métadonnées multi-sources, BookDrop, et synchronisation multi-appareils (Kobo, KOReader, OPDS, Komga, Hardcover, application mobile dédiée).
- **Licence** : **AGPL-3.0** (`LICENSE`, `NOTICE`).
- **Port par défaut** : `6060` (`SERVER_PORT` avec fallback `BOOKLORE_PORT:6060`, `backend/src/main/resources/application.yaml`).

### Stack Backend (`backend/build.gradle.kts`, `backend/DEVELOPMENT.md`)
- **Langage & Runtime** : **Java 25** avec `--enable-preview` et `--enable-native-access=ALL-UNNAMED`.
- **Build** : **Gradle 9.5.1** (Kotlin DSL, `dependencyLocking { lockAllConfigurations() }`), `Justfile` racine + `backend/Justfile`.
- **Framework** : **Spring Boot 4.2.0** (`spring-boot-starter-web`, `data-jpa`, `validation`, `websocket`, `actuator`, `security`, `mail`, `http-client`, `flyway`, `cache`).
- **ORM & Base de données** :
  - **Hibernate ORM 7.4.18.Final** avec bytecode enhancement (`enableLazyInitialization = true`, `enableAssociationManagement = false`).
  - **MariaDB** exclusivement en production (`org.mariadb.jdbc:mariadb-java-client:3.5.11`, image `lscr.io/linuxserver/mariadb:11.4.5` dans `deploy/compose/docker-compose.yml`), Testcontainers MariaDB pour les tests DB (`@Tag("database")`), et H2 uniquement dans une configuration dédiée `openApiExportRuntimeOnly` pour exporter `grimmory-openapi.json` sans DB (`backend/build.gradle.kts`, `backend/src/main/resources/application-openapi-export.yaml`).
  - **Flyway** (`flyway-mysql`) : 150 migrations versionnées `V1` à `V150` + callback `beforeRepair__cleanUpBookloreMigrations.sql` (`backend/src/main/resources/db/migration/`).
- **Sérialisation JSON** : **Jackson 3** (`tools.jackson.core:jackson-core` / `jackson-databind`) + annotations Jackson 2 compatibles.
- **Concurrence & Performance** (`backend/src/main/resources/application.yaml`, `backend/src/main/java/org/booklore/config/TaskExecutorConfig.java`) :
  - **Virtual Threads activés** (`spring.threads.virtual.enabled: true`), `HttpClient` HTTP/2 adossé à `Executors.newVirtualThreadPerTaskExecutor()`, `SimpleAsyncTaskScheduler` en virtual threads (`scheduler-`).
  - **Tomcat réduit** : `threads.max: 10`, `min-spare: 2` (les virtual threads gèrent la concurrence).
  - **HikariCP minimaliste** : `maximum-pool-size: 10`, `minimum-idle: 1`, `auto-commit: false` couplé à `hibernate.connection.provider_disables_autocommit: true` (réduit les roundtrips JDBC).
  - **Tuning Hibernate agressif** : `open-in-view: false`, `query.timeout: 30`, `plan_cache_max_size: 128`, `in_clause_parameter_padding: true`, `fail_on_pagination_over_collection_fetch: true`, `default_batch_fetch_size: 16`, `jdbc.batch_size: 100`, `jdbc.fetch_size: 50`, `order_inserts/order_updates/batch_versioned_data: true`, `default_null_ordering: last`, `log_slow_query: 500ms`.
  - **Executors dédiés** : `taskExecutor` (`async-`, core = CPUs, max = 2x CPUs, queue = 500, décoré avec `DelegatingSecurityContextRunnable`) et `libraryScanExecutor` (`library-scan-`, pool strictement mono-thread `1/1` pour sérialiser les scans).
- **Cache** : **Caffeine 3.3.1** (caches mémoire bornés pour métadonnées EPUB/PDF/CBX, rate limiting auth, JTI backchannel logout, documents DOM CFI).
- **Librairies métiers clés** :
  - `org.grimmory:pdfium4j:1.3.0` + classifieurs natifs (`natives-linux-x64`, `natives-linux-musl-x64`, `natives-linux-arm64`, `natives-darwin-*`, `natives-windows-*`) — fork/librairie maison Grimmory pour rendu PDF, outline, métadonnées et écriture XMP via PDFium natif.
  - `org.grimmory:epub4j-core:2.1.0` — fork maison Grimmory d'epub4j.
  - `com.github.RouHim:jaudiotagger:2.0.40` — lecture/écriture tags & artworks audio.
  - `com.github.junrar:junrar:8.1.2` + `org.apache.commons:commons-compress:1.28.0` + `org.tukaani:xz:1.12` — archives ZIP/RAR/7Z.
  - `com.twelvemonkeys.imageio` (`jpeg`, `tiff`, `webp`, `bmp` v3.15.3) — décodage/encodage d'images étendu.
  - `org.apache.tika:tika-core:4.2.0` — détection MIME par magic bytes (`MimeDetector`).
  - `org.jsoup:jsoup:1.24.1` — scraping HTML & parsing XML/XHTML.
  - `com.neovisionaries:nv-i18n:1.29` — normalisation ISO des langues.
  - `com.nimbusds:nimbus-jose-jwt:10.11` — JWT HMAC & validation OIDC/JWKS.
  - `org.freemarker:freemarker:2.3.35` — génération des fichiers EPUB (conversion CBX → EPUB pour Kobo).
  - `jakarta.xml.bind` / `jaxb-runtime` — sérialisation `ComicInfo.xml`.
  - `org.mapstruct:mapstruct:1.6.3` + Lombok `1.18.48`.
  - `io.projectreactor:reactor-core` — flux `Flux<BookMetadata>` / SSE streaming.
  - `org.springdoc:springdoc-openapi-starter-webmvc-api:3.2.1` + interface **Scalar** (`/api/docs`, `/api/openapi.json`, `ScalarController.java`, `static/scalar.html`).

### Stack Frontend (`frontend/package.json`, `frontend/DEVELOPMENT.md`)
- **Framework** : **Angular 22.3** (full standalone, zoneless avec Signals `signal`/`computed`/`linkedSignal`, injection via `inject()`, TypeScript 6.0).
- **Gestion d'état serveur** : **TanStack Angular Query v5** (`@tanstack/angular-query`), **TanStack Angular Table v9**, **TanStack Angular Virtual v6**, **TanStack Charts** + `d3-shape`.
- **UI & Design System** : cohabitation explicite entre le nouveau UI Grimmory (**Angular Aria + Tailwind CSS 4 + Lucide icons + Signal Forms** dans `src/app/shared/ui/`) et l'ancien UI BookLore (**Optimus UI `@openng/optimus-ui` + SCSS**).
- **Lecteurs embarqués** :
  - **Foliate.js** vendorisé dans `frontend/src/assets/foliate/` + `streaming-loader.js` maison.
  - **`@embedpdf/pdfium` & `@embedpdf/snippet` 2.15.1** (PDFium compilé en WebAssembly multi-thread).
  - Lecteur CBX maison avec `CanvasRendererComponent` et lecteur audio HTML5 `<audio>`.
- **Temps réel & Utilitaires** : `@stomp/rx-stomp` + `@stomp/stompjs`, `@jsverse/transloco` (i18n), `@angular/service-worker` (PWA), `dompurify`, `markdown-it`, `date-fns`, `@noble/hashes`, `ngx-infinite-scroll`, `ng-lazyload-image`.
- **Qualité / Tests** : Vitest 5, Playwright E2E, Oxlint + Angular ESLint + Stylelint (avec fichiers de suppression de dette `oxlint-suppressions.json`).

### Architecture Runtime & Déploiement (`Dockerfile`, `packaging/docker/entrypoint.sh`, `deploy/`)
- **Modèle tout-en-un (Single Fat JAR)** : Le `Dockerfile` multi-stage compile le frontend Angular (`node:26-alpine`), le copie dans `static/` du JAR Spring Boot (`gradle:9.5.1-jdk25-alpine`), et empaquette le tout sur `eclipse-temurin:25-jre-alpine`.
- **Binaires natifs embarqués dans l'image** :
  - **`ffprobe` 8.1** statique (copié depuis `mwader/static-ffmpeg:8.1` → `/usr/local/bin/ffprobe`) pour extraire les chapitres/durées audio.
  - **`kepubify` 4.0.4** (amd64 & arm64 vérifiés par SHA-256 → `/usr/local/bin/kepubify`) pour conversion EPUB → KEPUB Kobo.
  - `libarchive` Alpine (`ln -s /usr/lib/libarchive.so.13 /usr/lib/libarchive.so`), `libstdc++`, `libgcc`, `su-exec`.
- **Options JVM de production très instructives pour Yolk** (`Dockerfile` L69-86) :
  - `-XX:+UseShenandoahGC -XX:ShenandoahGCHeuristics=compact -XX:ShenandoahUncommitDelay=5000 -XX:ShenandoahGuaranteedGCInterval=30000` (GC basse latence qui rend rapidement la RAM à l'OS en conteneur).
  - `-XX:+UseCompactObjectHeaders` (JEP Java 25, réduit l'empreinte mémoire des objets Java).
  - `-XX:+UseStringDeduplication`, `-XX:MaxRAMPercentage=60.0`, `-XX:InitialRAMPercentage=8.0`, `-XX:MaxMetaspaceSize=256m`, `-XX:ReservedCodeCacheSize=48m`, `-Xss512k`, `-XX:MaxDirectMemorySize=256m`, `-XX:-UseBASE64Intrinsics`, `-XX:+ExitOnOutOfMemoryError`.
- **Entrypoint** : `packaging/docker/entrypoint.sh` crée dynamiquement l'utilisateur/groupe selon `USER_ID`/`GROUP_ID` (défaut 1000:1000), chown `/app/data`, `/bookdrop`, `/books`, et drop les privilèges via `su-exec`.
- **Modes de stockage** : `DISK_TYPE=LOCAL` (défaut) ou `DISK_TYPE=NETWORK` (NFS/SMB : désactive les opérations destructives/déplacements/écritures disque).
- **Déploiements fournis** : Docker Compose (`deploy/compose/docker-compose.yml`), Helm Chart Kubernetes (`deploy/helm/grimmory/`), Podman Quadlet (`deploy/podman/quadlet/`), template Unraid (`unraid.xml`).

---

## 2. Modèle de Domaine & Entités

Grimmory repose sur **63 tables/entités JPA** + **1 vue SQL `@Subselect`** (`backend/src/main/java/org/booklore/model/entity/`) et **49+ enums** (`backend/src/main/java/org/booklore/model/enums/`).

### Entités centrales du catalogue

| Entité / Table | Champs clés | Relations & Particularités |
|---|---|---|
| `BookEntity` (`book`) | `id`, `metadataMatchScore`, `metadataUpdatedAt`, `metadataForWriteUpdatedAt`, `isPhysical`, `addedOn`, `scannedOn`, `bookCoverHash` (20 chars), `audiobookCoverHash` (20 chars), `deleted`, `deletedAt`, `similarBooksJson` (TEXT JSON) | `1:1` `BookMetadataEntity`, `N:1` `LibraryEntity`, `N:1` `LibraryPathEntity`, `1:N` `BookFileEntity` (multi-formats + fichiers supplémentaires), `N:N` `ShelfEntity` (`book_shelf_mapping`), `1:N` `UserBookProgressEntity`. Supporte le soft-delete (`deleted`/`deletedAt`). |
| `BookFileEntity` (`book_file`) | `id`, `fileName` (1000), `fileSubPath` (512), `isBookFormat` (`is_book`), `folderBased` (`is_folder_based`), `bookType` (`BookFileType`), `isFixedLayout`, `archiveType` (`ZIP/RAR/SEVEN_ZIP/UNKNOWN`), `fileSizeKb`, `initialHash` (128), `currentHash` (128), `altFormatCurrentHash` (read-only), `description`, `addedOn`, **Audio** : `durationSeconds`, `bitrate`, `sampleRate`, `channels`, `codec`, `chapterCount`, `chapters` (`chapters_json` TEXT) | Découple proprement un *Livre logique* de ses *Fichiers physiques* : un livre peut contenir 0 fichier (`isPhysical=true`), 1 fichier principal, plusieurs formats alternatifs (`isBookFormat=true`, ex. EPUB + M4B + PDF), des fichiers annexes (`isBookFormat=false`, ex. PDF compagnon), ou un dossier audio (`folderBased=true`). |
| `BookMetadataEntity` (`book_metadata`) | `bookId` (PK partagée), `title`, `subtitle`, `publisher`, `publishedDate` (`LocalDate`), `description` (TEXT), `seriesName`, `seriesNumber` (`Float`), `seriesTotal`, `isbn13`, `isbn10`, `pageCount`, `language` (10), `rating`, `reviewCount`, `coverUpdatedOn`, `audiobookCoverUpdatedOn`, `narrator` (500), `abridged`, `ageRating` (`Integer`), `contentRating` (20), `embeddingVector` (TEXT), `embeddingUpdatedAt`, `searchText` (TEXT). **IDs & Notes externes** : `openlibraryId`, `asin`, `goodreadsId`, `goodreadsRating`/`ReviewCount`, `amazonRating`/`ReviewCount`, `hardcoverId`, `hardcoverBookId`, `hardcoverRating`/`ReviewCount`, `googleId`, `comicvineId`, `lubimyczytacId`/`Rating`, `ranobedbId`/`Rating`, `audibleId`/`Rating`/`ReviewCount`, `applebooksId`/`Rating`/`ReviewCount`, `doubanId`/`Rating`/`ReviewCount`. **46 colonnes `*_locked`** (`Boolean`) ! | `N:N` ordonné `@OrderColumn(name="sort_order")` vers `AuthorEntity` (`book_metadata_author_mapping`), `N:N` vers `CategoryEntity` (`category`), `MoodEntity` (`mood`), `TagEntity` (`tag`), `1:N` `BookReviewEntity` (`public_book_review`), `1:1` `ComicMetadataEntity` (`comic_metadata`). |
| `ComicMetadataEntity` (`comic_metadata`) | `bookId` (PK), `issueNumber`, `volumeName`, `volumeNumber`, `storyArc`, `storyArcNumber`, `alternateSeries`, `alternateIssue`, `imprint`, `format`, `blackAndWhite`, `manga`, `readingDirection`, `webLink`, `notes`, **24 colonnes `*_locked`** (dont verrous séparés par rôle de créateur !). | `N:N` vers `ComicCharacterEntity` (`comic_character`), `ComicTeamEntity` (`comic_team`), `ComicLocationEntity` (`comic_location`), `1:N` `ComicCreatorMappingEntity` (`comic_metadata_creator_mapping` avec rôle `ComicCreatorRole`: `PENCILLER`, `INKER`, `COLORIST`, `LETTERER`, `COVER_ARTIST`, `EDITOR`) → `ComicCreatorEntity`. |
| `AuthorEntity` (`author`) | `id`, `name`, `sortName` (255), `description` (TEXT), `asin` (20), **4 verrous** : `nameLocked`, `sortNameLocked`, `descriptionLocked`, `asinLocked`, `photoLocked`. | Entité de premier plan enrichissable (bio, photo, ASIN, nom de tri style Calibre). |
| `BookReviewEntity` (`public_book_review`) | `id`, `metadataProvider`, `reviewerName`, `title`, `rating` (`Float`), `date`, `body` (TEXT), `country`, `spoiler` (`Boolean`), `followersCount`, `textReviewsCount`. | Avis publics téléchargés depuis Amazon, Goodreads, Douban. |

### Bibliothèques, Étagères & Ingestion

| Entité / Table | Champs clés & Relations |
|---|---|
| `LibraryEntity` (`library`) | `id`, `name`, `sort` (JSON), `watch` (`boolean`), `icon`, `iconType` (`LUCIDE`/`CUSTOM_SVG`), `fileNamingPattern`, `formatPriority` (`List<BookFileType>`), `allowedFormats` (`List<BookFileType>`), `organizationMode` (`BOOK_PER_FILE`, `BOOK_PER_FOLDER`, `@Deprecated AUTO_DETECT`), `metadataSource` (`EMBEDDED`, `SIDECAR`, `PREFER_SIDECAR`, `PREFER_EMBEDDED`, `NONE`). `1:N` `LibraryPathEntity` (`library_path`), `N:N` `BookLoreUserEntity` (`user_library_mapping`). |
| `ShelfEntity` (`shelf`) | `id`, `user`, `name`, `sort`, `icon`, `iconType`, `isPublic`, `@Formula bookCount`, `N:N` `BookEntity` (`book_shelf_mapping`). |
| `MagicShelfEntity` (`magic_shelf`) | `id`, `userId`, `name`, `icon`, `iconType`, `filterJson` (arbre JSON récursif `GroupRule`), `isPublic`. |
| `BookdropFileEntity` (`bookdrop_file`) | `id`, `filePath`, `fileName`, `fileSize`, `status` (`PENDING_REVIEW`, `FINALIZED`, etc.), `originalMetadata` (JSON), `fetchedMetadata` (JSON), `createdAt`, `updatedAt`. |
| `MetadataFetchJobEntity` (`metadata_fetch_jobs`) & `MetadataFetchProposalEntity` (`metadata_fetch_proposals`) | Suivi des jobs de récupération métadonnées en mode "Review before apply" (`taskId`, `status`, `totalBooksCount`, `completedBooks`, propositions par livre `FETCHED`/`ACCEPTED`/`REJECTED` avec `metadataJson`). |

### Lecture, Progression, Annotations & Préférences Lecteurs

| Entité / Table | Champs clés & Relations |
|---|---|
| `UserBookProgressEntity` (`user_book_progress`) | Progression agrégée par `(user, book)` : `readStatus` (`ReadStatus`), `dateFinished`, `lastReadTime`, `personalRating` (Integer), `readStatusModifiedTime`, champs hérités par format (`pdfProgress`/`Percent`, `epubProgress`/`Href`/`Percent`, `cbxProgress`/`Percent`), **KOReader** (`koreaderProgress`, `koreaderProgressPercent`, `koreaderDevice`, `koreaderDeviceId`, `koreaderLastSyncTime`), **Kobo** (`koboProgressPercent`, `koboLocation`, `koboLocationType`, `koboLocationSource`, `koboProgressReceivedTime`, `koboStatusSentTime`, `koboProgressSentTime`). |
| `UserBookFileProgressEntity` (`user_book_file_progress`) | Progression granulaire par `(user, book_file)` (V100+) : `positionData` (CFI / page / ms+track), `positionHref`, `progressPercent`, `contentSourceProgressPercent` (progression intra-chapitre pour précision Kobo!), **`ttsPositionCfi`** (V131), `lastReadTime`. |
| `ReadingSessionEntity` (`reading_sessions`) | `id`, `user`, `book`, `bookType`, `startTime`, `endTime`, `durationSeconds`, `durationFormatted`, `startProgress`, `endProgress`, `progressDelta`, `startLocation`, `endLocation`, `createdAt`. |
| `AnnotationEntity` (`annotations`) | Surlignages EPUB/Ebook : `user`, `book`, `cfi` (1000), `text` (5000), `color`, `style` (`highlight`/`underline`/`squiggly`/`strikethrough`), `note` (5000), `chapterTitle`, `@Version version`. |
| `PdfAnnotationEntity` (`pdf_annotations`) | Stocke les annotations EmbedPDF sérialisées en LONGTEXT (`data` JSON par `(user, book)`, `@Version`). |
| `BookNoteEntity` (`book_notes`) & `BookNoteV2Entity` (`book_notes_v2`) | V1 : notes générales sur un livre (`title`, `content`). V2 : notes ancrées (`cfi` ou page CBX, `selectedText`, `noteContent`, `color`, `chapterTitle`, `@Version`). |
| `BookMarkEntity` (`book_marks`) | Signets multi-formats : `cfi` (EPUB), `positionMs` + `trackIndex` (Audiobook), `pageNumber` (PDF/CBX), `title`, `color`, `notes`, `priority`, `@Version`. |
| `NotebookEntryView` (`@Subselect` immutable) | Vue SQL `UNION ALL` agrégeant `annotations` (`HIGHLIGHT`), `book_notes_v2` (`NOTE`) et `book_marks` (`BOOKMARK`) avec IDs synthétiques (`id*3`, `id*3+1`, `id*3+2`) et `@Synchronize`. |
| Préférences lecteurs par livre | `EbookViewerPreferenceEntity` (`ebook_viewer_preference`), `EpubViewerPreferencesEntity` (`epub_viewer_preference`, legacy), `PdfViewerPreferencesEntity` (`pdf_viewer_preference`), `NewPdfViewerPreferencesEntity` (`new_pdf_viewer_preference`), `CbxViewerPreferencesEntity` (`cbx_viewer_preference`), `CustomFontEntity` (`custom_font`). |

### Utilisateurs, Sécurité, Protocoles, Email, Tâches & Système

| Entité / Table | Rôle |
|---|---|
| `BookLoreUserEntity` (`users`), `UserPermissionsEntity` (`user_permissions`), `UserSettingEntity` (`user_settings`), `UserContentRestrictionEntity` (`user_content_restriction`) | Profil utilisateur (`username`, `passwordHash`, `isDefaultPassword`, `name`, `email`, `locale`, `theme`, `themeAccent`, `themeSyncEnabled`, `uiFont`, `provisioningMethod` `LOCAL`/`OIDC`/`REMOTE`, `oidcSubject`, `oidcIssuer`, `avatarUrl`), **27 colonnes de permissions booléennes**, préférences clé/valeur JSON, restrictions parentales/contenu. |
| `JwtSecretEntity` (`jwt_secret`), `RefreshTokenEntity` (`refresh_token`), `OidcSessionEntity` (`oidc_session`), `OidcGroupMappingEntity` (`oidc_group_mapping`) | Secret JWT persistant en base, refresh tokens révocables, sessions OIDC (`oidcSessionId`, `idTokenHint`, `revoked`) pour Back-Channel Logout, mapping groupes OIDC → permissions & bibliothèques. |
| `KoboUserSettingsEntity` (`kobo_user_settings`), `KoboLibrarySnapshotEntity` (`kobo_library_snapshot`), `KoboSnapshotBookEntity` (`kobo_library_snapshot_book`), `KoboDeletedBookProgressEntity` (`kobo_removed_books_tracking`), `KoboReadingStateEntity` (`kobo_reading_state`), `KoboSpanMapEntity` (`kobo_span_map`) | Infrastructure complète de sync Kobo + table `kobo_span_map` (stocke le mapping `koboSpan` par `(book_file_id, file_hash)` en `LONG32` JSON) + stockage `hardcoverApiKey`/`hardcoverSyncEnabled` par utilisateur. |
| `KoreaderUserEntity` (`koreader_user`), `OpdsUserV2Entity` (`opds_user_v2`) | Identifiants dédiés KOReader (`passwordMD5` requis par le protocole, `syncEnabled`) et OPDS/Komga (`passwordHash` BCrypt, `OpdsSortOrder`). |
| `EmailProviderV2Entity` (`email_provider_v2`), `EmailRecipientV2Entity` (`email_recipient_v2`), `UserEmailProviderPreferenceEntity` (`user_email_provider_preference`) | Serveurs SMTP par utilisateur (ou partagés `shared=true`) et destinataires email/Kindle par utilisateur. |
| `AppSettingEntity` (`app_settings`), `TaskHistoryEntity` (`tasks`), `TaskCronConfigurationEntity` (`task_cron_configuration`), `AuditLogEntity` (`audit_log`), `AppMigrationEntity` (`app_migration`) | Réglages globaux JSON/texte, historique & planification cron 6-champs des tâches système, journal d'audit avec IP + code pays GeoIP, migrations applicatives Java idempotentes. |

### Principaux Enums Métier (`backend/src/main/java/org/booklore/model/enums/`)
- `BookFileType` : `PDF`, `EPUB`, `CBX`, `FB2`, `MOBI`, `AZW3`, `AUDIOBOOK`.
- `BookFileExtension` : `pdf`, `epub`, `cbz`, `cbr`, `cb7`, `mobi`, `azw3`, `azw`, `fb2`, `m4b`, `m4a`, `mp3`, `opus`.
- `ReadStatus` : `UNREAD`, `READING`, `RE_READING`, `READ`, `PARTIALLY_READ`, `PAUSED`, `WONT_READ`, `ABANDONED`, `UNSET` (9 statuts !).
- `MetadataProvider` (11) : `OpenLibrary`, `Amazon`, `GoodReads`, `Google`, `Hardcover`, `Comicvine`, `Douban`, `Lubimyczytac`, `Ranobedb`, `Audible`, `AppleBooks`.
- `ContentRating` : `EVERYONE`, `TEEN`, `MATURE`, `ADULT`, `EXPLICIT`.
- `ContentRestrictionType` : `CATEGORY`, `TAG`, `MOOD`, `AGE_RATING`, `CONTENT_RATING` × `ContentRestrictionMode` (`EXCLUDE`, `ALLOW_ONLY`).
- `SidecarSyncStatus` : `IN_SYNC`, `OUTDATED`, `MISSING`, `CONFLICT`, `NOT_APPLICABLE`.

---

## 3. Formats Médias Supportés & Traitement Fichiers

### Formats supportés (`BookFileExtension.java`, `BookFileType.java`, `service/fileprocessor/`)
| Catégorie | Extensions | Processeur / Extracteur | Écriture métadonnées dans fichier |
|---|---|---|---|
| **eBooks** | `.epub` | `EpubProcessor` / `EpubMetadataExtractor` (DOM XML OPF + `epub4j-core` fork) | **Oui** (`EpubMetadataWriter`, 1277 lignes — OPF + couverture + nettoyage artefacts Calibre) |
| **eBooks Kindle / FictionBook** | `.mobi`, `.azw`, `.azw3`, `.fb2` | `MobiProcessor`/`Azw3Processor` (`MobiBaseMetadataExtractor` parser binaire PalmDB/MOBI/KF8/EXTH maison), `Fb2Processor` (`Fb2MetadataExtractor` XML FictionBook 2.0) | Non (lecture seule + sidecar JSON) |
| **Documents** | `.pdf` | `PdfProcessor` / `PdfMetadataExtractor` (`org.grimmory:pdfium4j` natif + XMP Dublin Core / Calibre / BookLore) | **Oui** (`PdfMetadataWriter` via `pdfium4j` `XmpMetadataWriter`) |
| **Comics / Mangas** | `.cbz`, `.cbr`, `.cb7` | `CbxProcessor` / `CbxMetadataExtractor` (`ArchiveService` : Commons Compress ZIP & 7z, Junrar RAR + `ComicInfo.xml` JAXB) | **Oui** (`CbxMetadataWriter` écrit `ComicInfo.xml` ; si `convertCbrCb7ToCbz=true`, convertit automatiquement CBR/CB7 en CBZ !) |
| **Livres Audio** | `.m4b`, `.m4a`, `.mp3`, `.opus` (fichier unique OU dossier multi-pistes `folderBased=true`) | `AudiobookProcessor` / `AudiobookMetadataExtractor` (`jaudiotagger` + `ffprobe` pour chapitres/durées) | **Oui** (`AudiobookMetadataWriter` via `jaudiotagger` : Album/Title, Artist/AlbumArtist, Composer=Narrator, Grouping=Series, Cover artwork) |
| **Livres Physiques** | Aucun fichier (`isPhysical=true`, badge `PHY`) | `PhysicalBookService` + `POST /api/v1/books/physical` + import ISBN en lot | N/A |
| **Fichiers supplémentaires** | Tout format (`AdditionalFileType`: `ALTERNATIVE_FORMAT` ou `SUPPLEMENTARY`) | `AdditionalFileController`, `AdditionalFileService`, `BookFileAttachmentService`, `BookFileDetachmentService` | Selon format |

### Détails d'extraction des métadonnées embarquées (`service/metadata/extractor/`)
- **EPUB (`EpubMetadataExtractor.java`)** : lit `OPF` (EPUB2 & EPUB3), gère les préfixes `booklore:*`, `calibre:series`, `calibre:series_index`, `calibre:pages`, `calibre:user_metadata` JSON (extrait aussi moods/tags personnalisés Calibre!), `belongs-to-collection` / `group-position`, `rendition:layout=pre-paginated` (positionne `BookFileEntity.isFixedLayout`!), rôles `opf:role`, identifiants `urn:isbn:...`, `amazon`, `asin`, `mobi-asin`, `goodreads`, etc.
- **PDF (`PdfMetadataExtractor.java`)** : extrait XMP (`dc:*`, `calibre:series`, `booklore:*`, identifiants qualifiés ISBN/ASIN) + rendu page 1 via `pdfium4j` natif (avec gestion gracieuse `OutOfMemoryError` et `NegativeArraySizeException` sur PDF corrompus dans `PdfProcessor.java`).
- **CBX (`CbxMetadataExtractor.java`)** : parse `ComicInfo.xml` complet (40+ champs : Series, Number, Count, Volume, StoryArc, AlternateSeries, Imprint, Format, BlackAndWhite, Manga, AgeRating, GTIN→ISBN13, Writer/Penciller/Inker/Colorist/Letterer/CoverArtist/Editor, Characters, Teams, Locations, Summary, Notes, Web URLs parsées pour extraire ComicVine/Goodreads/ASIN), détecte la couverture via `<Pages><Page Type="FrontCover" Image="..." ImageFile="..."/>` ou première image triée naturellement (`JPG, JPEG, PNG, WEBP, AVIF, HEIC, GIF, BMP`). **Note** : `ArchiveUtils.detectArchiveType()` utilise **Apache Tika** (magic bytes) avec fallback extension, gérant ainsi un `.cbr` qui serait en réalité un ZIP ! `ArchiveService` utilise un **striped locking de 256 `ReentrantLock`** par chemin de fichier pour la sûreté concurrentielle.
- **MOBI / AZW3 (`MobiBaseMetadataExtractor.java`)** : parser binaire pur Java des headers PalmDB, PalmDOC, MOBI, KF8 boundary et enregistrements EXTH (titre, auteurs, éditeur, ISBN, ASIN, description, langue, couverture par index EXTH ou magic bytes JPEG/PNG/GIF).
- **FB2 (`Fb2MetadataExtractor.java`)** : parse `title-info`, `publish-info`, `document-info`, `<sequence name="" number="">`, genres, keywords, `<binary>` base64 pour la couverture.
- **Audiobooks (`AudiobookMetadataExtractor.java`, `AudioMetadataService.java`)** : lit tags `jaudiotagger` (Composer → `narrator`, Grouping → `seriesName`, Track/Total → `seriesNumber`/`seriesTotal`), extrait les chapitres par priorité **ID3v2 `CHAP` frames → `ffprobe` JSON** (M4B/MP4/Opus), et pour les dossiers multi-fichiers trie naturellement les pistes (`Track 1, Track 2, ..., Track 10`) et synthétise les chapitres cumulés.

### Empreintes / Hash (`service/file/FileFingerprint.java`)
- **Algorithme KOReader Partial MD5** : lit jusqu'à 12 blocs de 1024 octets aux offsets exponentiels `1024 << (2 * i)` pour `i = -1..10` (256 B, 1 KB, 4 KB, ..., 1 GB) puis MD5. Ultra rapide même sur des fichiers de plusieurs Go, et **directement compatible avec le protocole de synchronisation KOReader**.
- **Hash de dossier audio** (`generateFolderHash`) : MD5 combinant le partial hash du premier fichier audio (trié alphabétiquement) + le nombre de fichiers audio du dossier.
- Deux hash conservés sur `BookFileEntity` : `initialHash` (à l'ingestion) et `currentHash` (mis à jour si Grimmory réécrit les métadonnées dans le fichier).

### Couvertures (`BookCoverService.java`, `CoverImageGenerator.java`, `FileService.java`, `CoverCroppingSettings.java`)
- **Double couverture indépendante** : chaque livre peut avoir une couverture livre (`cover.jpg` / `thumbnail.jpg` + `bookCoverHash`) **ET** une couverture livre audio carrée séparée (`audiobook-cover.jpg` / `audiobook-thumbnail.jpg` + `audiobookCoverHash`), avec verrous séparés (`coverLocked` / `audiobookCoverLocked`).
- **Fallback couverture de dossier** : si le fichier n'embarque pas de couverture, `AbstractFileProcessor` cherche une image `cover.*` dans le dossier du livre (en mode `BOOK_PER_FOLDER` ou dossier audio).
- **Recadrage automatique / Smart Cropping (`CoverCroppingSettings`)** : `verticalCroppingEnabled`, `horizontalCroppingEnabled`, `aspectRatioThreshold`, `smartCroppingEnabled` (ignore les bandes de couleur unie en haut des pages de webtoons avant de recadrer).
- **Générateur de couvertures procédurales (`CoverImageGenerator.java`)** : génère en Java2D (`1200x1600` supersamplé 2x pour livres, `1200x1200` carré pour audiobooks) de vraies couvertures typographiques avec palettes déterministes par titre, dégradés, bokeh, texture, cadre, titre/sous-titre/séparateur/auteur et vignettage ! Utilisable à l'unité ou en masse (`bulk-generate-custom-covers`).
- **Actions de couverture** : upload fichier, import depuis URL (protégé SSRF), recherche DuckDuckGo en SSE, régénération depuis le fichier source (unitaire ou masse), upload d'une couverture unique appliquée en masse (`bulk-upload-cover`).

### Écriture des métadonnées, Sidecars JSON & Organisation sur disque
- **Écriture dans les fichiers originaux (`MetadataPersistenceSettings.java`)** : activable indépendamment par format (`epub`, `pdf`, `cbx`, `audiobook`) avec seuil `maxFileSizeInMb`, création systématique d'une sauvegarde `.bak` temporaire et rollback automatique en cas d'échec.
- **Conversion CBR/CB7 → CBZ** : `convertCbrCb7ToCbz` convertit automatiquement une archive RAR/7Z en ZIP CBZ lors de l'écriture de `ComicInfo.xml`.
- **Fichiers Sidecar JSON (`service/metadata/sidecar/`, `grimmory-docs/.../sidecar-files.mdx`)** :
  - Format `<book>.metadata.json` (`version: "1.0"`, `generatedBy: "grimmory"`) + fichier image de couverture optionnel (`includeCoverFile`).
  - Modes `SidecarSettings` : `enabled`, `writeOnUpdate`, `writeOnScan`, `includeCoverFile`.
  - Stratégie par bibliothèque (`LibraryEntity.metadataSource`) : `EMBEDDED`, `SIDECAR`, `PREFER_SIDECAR`, `PREFER_EMBEDDED`, `NONE`.
  - Suivi d'état `SidecarSyncStatus` (`IN_SYNC`, `OUTDATED`, `MISSING`, `CONFLICT`, `NOT_APPLICABLE`) + export/import manuel par livre ou sur toute une bibliothèque (`SidecarController.java`).
- **Modèles de nommage & déplacement de fichiers (`PathPatternResolver.java`, `FileMoveService.java`, `FileMoveHelper.java`)** :
  - Placeholders : `{authors}`, `{title}`, `{subtitle}`, `{year}`, `{series}`, `{seriesIndex}` (padding `%02d`, gère les décimaux ex. `01.5`), `{language}`, `{publisher}`, `{isbn}`, `{currentFilename}`, `{extension}`.
  - Blocs conditionnels avec fallback `else` : `<{series}/><{seriesIndex} - >{title}` ou `<{authors}|Unknown Author>`.
  - Modificateurs : `:first`, `:sort` (`Nom, Prénom`), `:initial` (initiale du nom de famille du premier auteur), `:upper`, `:lower`.
  - Troncature **UTF-8 byte-accurate** (`MAX_COMPONENT_BYTES=200`, `MAX_FILESYSTEM_COMPONENT_BYTES=245`, `MAX_AUTHOR_BYTES=180` avec suffixe `" et al."`) pour ne jamais casser les limites ext4/NTFS de 255 octets.
  - Déplacement transactionnel sûr : désenregistre temporairement le watcher (`MonitoringRegistrationService`), attend le drain des événements (`300ms`), déplace via `.tmp_move` avec retry + rollback, nettoie récursivement les dossiers parents vides (en ignorant `.DS_Store`/`Thumbs.db` et sans jamais supprimer la racine bibliothèque ni suivre de symlinks).
  - Mode `moveFilesToLibraryPattern` : renomme/déplace automatiquement les fichiers dès que les métadonnées changent.
- **Conversions de formats** :
  - EPUB → KEPUB à la volée pour Kobo (`KepubConversionService` via `kepubify`).
  - CBZ/CBR/CB7 → EPUB → KEPUB à la volée pour Kobo (`CbxConversionService` via templates FreeMarker + compression JPEG configurable).
  - CBR/CB7 → CBZ lors de l'écriture de métadonnées (`CbxMetadataWriter`).
  - Pas de convertisseur généraliste type Calibre `ebook-convert` (ex. MOBI→EPUB ou PDF→EPUB non supportés).

---

## 4. Ingestion, Scan, Surveillance & Import

### Surveillance temps réel (`service/monitoring/`, `service/watcher/`)
- **`LibraryWatchService.java`** (implémente `SmartLifecycle`) : utilise `java.nio.file.WatchService` sur tous les répertoires et sous-répertoires des bibliothèques ayant `watch = true` (désactivé si `DISK_TYPE=NETWORK`).
- **`LibraryFileEventProcessor.java` & `PendingDeletionPool.java`** :
  - **Debounce création de dossiers** (`pendingFolderCreates`) : réinitialise le timer tant que de nouveaux fichiers arrivent dans un dossier (indispensable lors d'une copie de dossier audiobook multi-fichiers ou d'un transfert réseau).
  - **Détection intelligente des déplacements/renommages (`PendingDeletionPool`)** : un `ENTRY_DELETE` met le fichier en attente avant suppression définitive ; si un `ENTRY_CREATE` survient avec le même `FileFingerprint`, Grimmory met à jour le chemin du `BookFileEntity` existant **sans perdre métadonnées, étagères ni progression de lecture**.
  - **Détection automatique d'audiobooks en dossier** (`analyzeFolderForAudiobook`) : 2+ fichiers audio dans un dossier sont traités comme un seul `BookFileEntity(folderBased=true)`.

### Modes d'organisation des bibliothèques (`LibraryOrganizationMode.java`, `BookGroupingService.java`, `grimmory-docs/.../organization-modes.mdx`)
Choisi à la création de la bibliothèque (non modifiable ensuite) :
1. **`BOOK_PER_FILE`** : chaque fichier = un livre distinct (sauf dossiers multi-pistes audio qui restent regroupés en un seul audiobook).
2. **`BOOK_PER_FOLDER`** : tous les fichiers d'un même sous-dossier parent immédiat sont regroupés dans un seul `BookEntity` multi-formats (EPUB + PDF + M4B = 1 livre). Les fichiers directement à la racine restent individuels. **Audio absorption** : un sous-dossier audio (`BookFolder/audiobook/*.mp3`) sous un dossier contenant un ebook est automatiquement absorbé dans le même livre !
3. **`AUTO_DETECT`** (`@Deprecated`, hérité des anciennes versions).
- **`allowedFormats`** : chaque bibliothèque peut restreindre les types de fichiers ingérés (`BookFileType`).
- **`formatPriority`** : ordre de préférence des formats par bibliothèque (utilisé pour choisir le fichier principal, les suggestions de fusion de doublons, etc.).

### BookDrop (sas de quarantaine & pré-traitement — `service/bookdrop/`, `BookdropFileController.java`)
- Dossier surveillé dédié (`APP_BOOKDROP_FOLDER`, défaut `/bookdrop`) + tâche planifiée optionnelle `BOOKDROP_PERIODIC_SCANNING` (pour montages NFS/SMB où inotify ne fonctionne pas) + bouton manuel `POST /api/v1/bookdrop/rescan`.
- **Upload direct vers BookDrop** : `POST /api/v1/files/upload/bookdrop`.
- **Pipeline automatique** : détection → extraction des métadonnées embarquées (`originalMetadata`) → enrichissement automatique en ligne optionnel (`metadata_download_on_bookdrop` → `fetchedMetadata`) → notification temps réel WebSocket (`/queue/bookdrop-file`).
- **Interface de revue (`BookdropFileReviewComponent`)** :
  - Comparaison côte-à-côte métadonnées originales vs récupérées champ par champ.
  - **Édition par lot** (`BookdropBulkEditService`, par lots de 500, supporte `selectAll` + `excludedIds`).
  - **Extracteur par pattern de nom de fichier (`FilenamePatternExtractor.java`)** : extrait `{Authors}`, `{Title}`, `{Subtitle}`, `{SeriesName}`, `{SeriesNumber}`, `{SeriesTotal}`, `{Published}`, `{Publisher}`, `{Language}`, `{ISBN10}`, `{ISBN13}`, `{ASIN}`, wildcard `*`, et regex personnalisées `{Field:regex}`. Prévisualisation sur 5 fichiers, parsing flexible de dates (YYYY, YY, YYYYMMDD, YYYY-MM, MM-YYYY, DD/MM/YYYY...), et **protection ReDoS via timeout de 5 secondes** sur un exécuteur virtual-thread !
  - **Finalisation (`POST /api/v1/bookdrop/imports/finalize`)** : déplace les fichiers validés vers la bibliothèque/chemin cible en appliquant le pattern de nommage, ou les supprime (`POST /api/v1/bookdrop/files/discard`).

### Upload direct, Remplacement de contenu, Rattachement & Détection de doublons
- **Upload direct en bibliothèque** (`POST /api/v1/files/upload`) : vérifie `maxFileUploadSizeInMb` (jusqu'à `1024MB` côté Spring multipart), `allowedFormats`, extrait les métadonnées, résout le `PathPatternResolver` et place le fichier dans l'arborescence de la bibliothèque.
- **Upload de fichiers additionnels / formats alternatifs** (`POST /api/v1/books/{bookId}/files`) et **Remplacement du binaire d'un livre** (`PUT /api/v1/books/{bookId}/content`, utilisé notamment par l'éditeur PDF).
- **Détection & fusion de doublons (`DuplicateDetectionService.java`, `POST /api/v1/books/duplicates`, `BookFileAttachmentService.java`, `BookFileDetachmentService.java`)** :
  - 5 signaux cumulables en cascade : `ISBN` (convertit ISBN-10 → ISBN-13), `EXTERNAL_ID` (Union-Find sur Goodreads/Hardcover/Google/ASIN/Audible/ComicVine/AppleBooks/OpenLibrary), `TITLE_AUTHOR` (normalisation + Union-Find sur chevauchement d'auteurs), `DIRECTORY` (même sous-dossier), `FILENAME` (nom normalisé).
  - Propose automatiquement le meilleur livre cible (selon `formatPriority`, nombre de formats, `metadataMatchScore`, conformité au `fileNamingPattern`, ID).
  - Fusionne (`POST /api/v1/books/{targetBookId}/attach-file` avec option `moveFiles`) ou détache un fichier en nouveau livre (`POST /api/v1/books/{bookId}/files/{fileId}/detach` avec option `copyMetadata`).
- **Import en masse d'ISBN (Livres physiques)** : coller une liste ou importer `.txt`/`.csv`/`.tsv` (détection auto séparateur/en-têtes, déduplication, validation ISBN-10/13, appels séquentiels `POST /api/v1/books/metadata/isbn-lookup` avec progression et annulation — `grimmory-docs/.../physical-books.mdx`).
- **Import depuis Calibre / Goodreads CSV / autres serveurs** : Pas d'importateur dédié `metadata.db` Calibre ni d'import CSV Goodreads ; en revanche, Grimmory lit nativement les métadonnées OPF/XMP écrites par Calibre (`calibre:series`, `calibre:user_metadata`, `calibre:pages`) et les sidecars JSON.

---

## 5. Acquisition, Veille & Automatisation (*arr / Recherche / Requêtes)

**Non supporté.**
- Aucune intégration Readarr / LazyLibrarian / Prowlarr / Jackett / Torznab / Newznab / Anna's Archive / Z-Library / clients de téléchargement (qBittorrent, SABnzbd, Transmission) ni système de requêtes d'acquisition ou de surveillance de sorties à venir dans le code.
- Seul point de jonction passif avec des outils externes d'acquisition : le dossier surveillé **BookDrop** (`/bookdrop`) + les bibliothèques surveillées (`watch=true`) qui supportent les hardlinks (mentionné dans `unraid.xml`).

---

## 6. Métadonnées & Enrichissement Externe

### Fournisseurs de métadonnées (11 livres + 1 auteurs + 1 couvertures)
Tous configurables dans `MetadataProviderSettings.java` et `backend/src/main/java/org/booklore/service/metadata/parser/` :

| Fournisseur | Méthode / API | Configuration | Particularités & Champs notables |
|---|---|---|---|
| **Google Books** (`GoogleParser.java`) | REST API `googleapis.com/books/v1/volumes` | `enabled`, `apiKey` (optionnelle, header `X-Goog-Api-Key`), `language` | Recherche ISBN puis Titre/Auteur, nettoie `&edge=curl` sur les couvertures, rate-limit interne. |
| **Open Library** (`OpenLibraryParser.java`) | REST/Solr `openlibrary.org` + `covers.openlibrary.org` | `enabled` | Rate-limiter interne respectant la limite officielle de **180 req/min**, requêtes Solr échappées. |
| **Amazon** (`AmazonBookParser.java`) | Scraping HTML Jsoup (`/dp/`, recherche) | `enabled`, `domain` (**22 domaines régionaux** : `com`, `co.uk`, `de`, `fr`, `it`, `es`, `ca`, `com.au`, `co.jp`, `in`, `com.br`, `com.mx`, `nl`, `se`, `pl`, `ae`, `sa`, `cn`, `sg`, `tr`, `eg`, `com.be`), `cookie` optionnel | Implémente `DetailedMetadataProvider`, ASIN, notes, nombre d'avis, **avis publics**, séries. |
| **Goodreads** (`GoodReadsParser.java`) | Autocomplete JSON + redirect ISBN + **AWS AppSync GraphQL** | `enabled` | Implémente `DetailedMetadataProvider`, `fetchMetadataStream` réactif `Flux`, délais aléatoires anti-ban (`500-1500ms`), notes/compteurs, **avis publics** (avec spoiler/followers). |
| **Hardcover** (`HardcoverParser.java`, `parser/hardcover/*`) | API GraphQL `api.hardcover.app/v1/graphql` | `enabled`, `apiKey` (Bearer token) | Recherche ISBN + Titre/Auteur, filtre intelligent des moods/tags (`HardcoverMoodFilter`), stocke `hardcoverId` (slug) + `hardcoverBookId`, notes/avis, séries. |
| **ComicVine** (`ComicvineBookParser.java`) | REST API `comicvine.gamespot.com/api/` | `enabled`, `apiKey` | Implémente `DetailedMetadataProvider`, gestion rate-limit HTTP, recherche volume/numéro, peuple `ComicMetadataEntity` (personnages, équipes, lieux, créateurs par rôle, story arc, imprint). |
| **Audible** (`AudibleParser.java`) | API catalogue `api.audible.<tld>/` | `enabled`, `domain` (**10 domaines** : `com`, `co.uk`, `de`, `fr`, `it`, `es`, `ca`, `com.au`, `co.jp`, `in`) | Implémente `DetailedMetadataProvider`, recherche ASIN/terme, **narrateur**, **abridged**, notes/avis Audible, couvertures carrées haute résolution. |
| **Apple Books** (`AppleBooksParser.java`) | iTunes Search & Lookup API (`itunes.apple.com`) | `enabled`, `country` | Recherche ISBN/terme, notes et nombre d'avis Apple Books. |
| **Douban** (`DoubanBookParser.java`) | Scraping `search.douban.com` & `book.douban.com/subject/{id}` | `enabled` | Spécialisé livres chinois, notes/compteurs Douban et **avis publics**. |
| **LubimyCzytać** (`LubimyCzytacParser.java`) | Scraping `lubimyczytac.pl/szukaj/ksiazki` | `enabled` | Spécialisé livres polonais, notes LubimyCzytać, genres, backoff sur retry. |
| **RanobeDB** (`RanobeDbParser.java`) | REST API `ranobedb.org/api/v0/` + `images.ranobedb.org` | `enabled`, `preferRomaji` | Spécialisé Light Novels japonais, rate-limiter token-bucket maison, staff/auteurs, notes RanobeDB. |
| **Audnexus (Auteurs)** (`AudnexusAuthorParser.java`) | REST API `api.audnex.us` | Actif pour l'enrichissement auteur | Biographie, ASIN, photo d'auteur ; supporte recherche manuelle, quick-match et **auto-match en lot par SSE** (`POST /api/v1/authors/auto-match`). |
| **DuckDuckGo (Couvertures & Photos)** (`DuckDuckGoCoverService.java`) | Recherche d'images DuckDuckGo | Natif | Streame les candidats de couverture (`POST /api/v1/books/{bookId}/metadata/covers`) et de photos d'auteurs (`GET /api/v1/authors/{authorId}/search-photos`) en **SSE (`text/event-stream`)**. |

### Moteur de règles, Priorités, Verrous & Révision manuelle
- **Matrice de priorité champ par champ (`MetadataRefreshOptions.FieldOptions`)** : pour chacun des **43 champs** (titre, sous-titre, description, auteurs, éditeur, date, série/numéro/total, ISBN10/13, langue, catégories, couverture, pages, moods, tags, tous les IDs et notes par fournisseur), on définit une cascade **`p1` → `p2` → `p3` → `p4`** + un interrupteur `EnabledFields` par champ.
- **Surcharges par bibliothèque** (`LIBRARY_METADATA_REFRESH_OPTIONS`) : chaque bibliothèque peut avoir sa propre grille de priorités (ex. ComicVine pour Comics, Audible pour Audiobooks, RanobeDB pour Light Novels).
- **3 modes de remplacement (`MetadataReplaceMode`)** : `REPLACE_MISSING` (défaut, ne remplit que les champs vides), `REPLACE_ALL`, `REPLACE_WHEN_PROVIDED` + toggles `refreshCovers`, `mergeCategories`.
- **Workflow de révision avant application (`reviewBeforeApply=true`)** : crée un `MetadataFetchJobEntity` et des `MetadataFetchProposalEntity` (`FETCHED`/`ACCEPTED`/`REJECTED`) consultables dans le widget de progression et validables/rejetables livre par livre (`MetadataTaskController.java`).
- **Recherche interactive en streaming SSE** : `POST /api/v1/books/{bookId}/metadata/prospective` diffuse les résultats au fil de l'eau depuis chaque provider en parallèle, avec comparaison avant/après dans le Metadata Center.
- **Verrouillage granulaire** :
  - **46 verrous booléens** sur `BookMetadataEntity`, **24 verrous** sur `ComicMetadataEntity` (y compris par rôle de créateur !), **4 verrous** sur `AuthorEntity`.
  - Verrouillage/déverrouillage global par lot (`PUT /api/v1/books/metadata/toggle-all-lock`) ou ciblé par champ (`PUT /api/v1/books/metadata/toggle-field-locks`).
- **Score de complétude des métadonnées (`MetadataMatchService.java`, `MetadataMatchWeights.java`)** : score pondéré configurable par champ (ex. titre=10, description=10, auteurs=10, catégories=10, éditeur=5, ratings=2..4...), recalculable globalement (`POST /api/v1/books/metadata/recalculate-match-scores`), filtrable par tranches (`match_score`).
- **Avis publics (`MetadataPublicReviewsSettings.java`, `BookReviewController.java`)** : téléchargement manuel ou automatique à l'ouverture d'un livre (`autoDownloadEnabled`), configurable par source (Amazon, Goodreads, Douban) avec plafond `maxReviews`, suppression unitaire ou totale, verrou `reviewsLocked`.
- **Édition en masse & Metadata Manager (`MetadataManagementService.java`)** :
  - Édition par lot de N livres simultanément (`PUT /api/v1/books/bulk-edit-metadata`) OU édition séquentielle rapide "un par un" (`MultibookMetadataEditorDialog`).
  - **Metadata Manager** (`/metadata-manager`) : sur 7 taxonomies (`authors`, `categories`, `moods`, `tags`, `series`, `publishers`, `languages`), permet de **fusionner** (consolidate), **renommer**, **séparer** une valeur combinée en plusieurs valeurs séparées par virgules (ex. `"Mystery & Detective"` → `Mystery, Detective`), **supprimer** globalement, et dispose d'un filtre **"Select Similar"** pour repérer les variantes quasi-identiques. Propage automatiquement les changements dans les fichiers originaux et les déplacements disque si activés.

---

## 7. Bibliothèques, Organisation, Collections & Étagères

### Bibliothèques (`LibraryController.java`, `LibraryService.java`)
- Multi-chemins : une bibliothèque peut agréger plusieurs répertoires racines (`LibraryPathEntity`) via un sélecteur de dossiers serveur (`GET /api/v1/path`).
- Options par bibliothèque : nom, icône (`LUCIDE` ou `CUSTOM_SVG`), mode de surveillance (`watch`), `organizationMode` (`BOOK_PER_FILE`/`BOOK_PER_FOLDER`), `allowedFormats`, `formatPriority`, `metadataSource` (embedded/sidecar), `fileNamingPattern` dédié, grille de métadonnées dédiée, tri par défaut.
- **Surveillance santé des montages** (`GET /api/v1/libraries/health` + WebSocket `LIBRARY_HEALTH`).
- Comptage par format (`GET /api/v1/libraries/{libraryId}/format-counts`).

### Étagères classiques (Shelves — `ShelfController.java`, `ShelfService.java`)
- Étagères personnelles par utilisateur, pouvant être rendues **publiques** (`isPublic=true`, visibles en lecture seule par tous les utilisateurs).
- Icône personnalisable (`LUCIDE` / `CUSTOM_SVG`), tri dédié, compteur dynamique `@Formula`.
- **Étagère spéciale Kobo** (`ShelfType.KOBO`, icône `tablet`) : sert de file de synchronisation vers la liseuse Kobo de l'utilisateur.
- Vue dédiée **"Livres non classés" (`/unshelved-books`)** : affiche les livres n'appartenant à aucune étagère de l'utilisateur.

### Magic Shelves (Étagères intelligentes — `MagicShelfController.java`, `BookRuleEvaluatorService.java`)
Moteur de règles ultra-complet compilé dynamiquement en `JPA Criteria Specification<BookEntity>` :
- **Structure récursive** : groupes imbriqués (`GroupRule`) avec combinateur `AND` / `OR` à profondeur arbitraire, privées ou publiques (`isPublic`).
- **19 Opérateurs (`RuleOperator.java`)** :
  - Comparaison : `equals`, `not_equals`, `greater_than`, `greater_than_equal_to`, `less_than`, `less_than_equal_to`, `in_between`.
  - Texte : `contains`, `does_not_contain`, `starts_with`, `ends_with`.
  - Présence : `is_empty`, `is_not_empty`.
  - Multi-valeurs : `includes_any`, `excludes_all`, `includes_all`.
  - Dates relatives : `within_last` (N `days`/`weeks`/`months`/`years`), `older_than`, `this_period` (`week`, `month`, `year`).
- **56 Champs (`RuleField.java`)** :
  - *Organisation* : `library`, `shelf`, `isPhysical`.
  - *Bibliographique* : `title`, `subtitle`, `description`, `authors`, `categories`, `genre`, `moods`, `tags`, `publisher`, `publishedDate`, `language`, `pageCount`, `isbn13`, `isbn10`, `ageRating`, `contentRating`.
  - *Séries (simples + composites !)* : `seriesName`, `seriesNumber`, `seriesTotal`, **`seriesStatus`** (`reading`, `not_started`, `fully_read`, `completed`, `ongoing`), **`seriesGaps`** (`any_gap`, `missing_first`, `missing_latest`, `duplicate_number`), **`seriesPosition`** (`next_unread`, `first_in_series`, `last_in_series`).
  - *Notes & Avis* : `personalRating`, `amazonRating`/`ReviewCount`, `goodreadsRating`/`ReviewCount`, `hardcoverRating`/`ReviewCount`, `ranobedbRating`, `lubimyczytacRating`, `audibleRating`/`ReviewCount`, `applebooksRating`/`ReviewCount`, `doubanRating`/`ReviewCount`.
  - *Lecture & Dates* : `readStatus`, `readingProgress`, `dateFinished`, `lastReadTime`, `addedOn`.
  - *Fichier & Audio* : `fileType`, `fileSize`, `metadataScore`, `narrator`, `abridged`, `audiobookDuration`, `audiobookCodec`, `audiobookChapterCount`, `audiobookBitrate`.
  - *Complétude (`metadataPresence`)* : teste la présence/absence de `thumbnailUrl`, `personalRating`, `audiobookDuration`, `authors`, `categories`, `moods`, `tags`, `comicCharacters`, `comicTeams`, `comicLocations`, et chacun des 6 rôles `comicPencillers`/`Inkers`/`Colorists`/`Letterers`/`CoverArtists`/`Editors`, ainsi que les champs scalaires !

### Séries, Auteurs & Taxonomies
- **Séries** (`/series`, `/series/:seriesName`, `BookSeriesCollapsePageFetcher.java`) : regroupement automatique par `seriesName`, vue dédiée navigateur de séries avec recherche/filtre par statut/tri, **mode "Collapse Series"** dans les vues livres (`enableSeriesView`), et page détail de série triée par `seriesNumber` (Float supportant `1.5`, `0.5`).
- **Auteurs** (`/authors`, `/author/:authorId`, `AuthorController.java`, `AuthorSortName.java`) : entité enrichissable (biographie, photo locale + miniature, ASIN, `sortName` calculé selon l'algorithme `author_to_author_sort` adapté de Calibre), navigateur dédié paginé par curseur avec 8 facettes et 12 tris.
- **Taxonomies riches** : `categories` (genres), `tags`, `moods`, plus taxonomies comics (`comic_character`, `comic_team`, `comic_location`, `comic_creator` typé par rôle).

---

## 8. Navigation, Découverte, Recherche & Filtrage

### Dashboard personnalisable (`features/dashboard/`, `dashboard-config.model.ts`)
- Composé de bandeaux horizontaux réordonnables et activables individuellement (`dashboardConfig` par utilisateur).
- **8 types de bandeaux (`ScrollerType`)** :
  1. `LAST_READ` (Continuer à lire — ebooks/PDF/comics en statut `READING`/`RE_READING`/`PAUSED`)
  2. `LAST_LISTENED` (Continuer à écouter — audiobooks en cours)
  3. `LATEST_ADDED` (Derniers ajouts)
  4. `RECENTLY_FINISHED` (Terminés récemment)
  5. `RANDOM` (Découverte aléatoire excluant déjà lus/en cours/abandonnés/ne lira pas)
  6. `LIBRARY` (carrousel d'une bibliothèque spécifique avec tri personnalisable)
  7. `SHELF` (carrousel d'une étagère spécifique)
  8. `MAGIC_SHELF` (carrousel d'une Magic Shelf spécifique)
- Chaque bandeau dispose d'un lien "Voir tout" vers `/dashboard/:rowId/books`.

### Vues de navigation & Pagination haute performance (`org.booklore.browse.*`, `service/browse/`)
- **Pagination par curseur (Keyset pagination)** : `CursorCodec`, `CursorState`, `BrowsePager`, `ParamsHash` (aucune dégradation `OFFSET` sur grandes bibliothèques !).
- **Modes d'affichage** : Grille de couvertures (avec sélecteur de densité `grid-density-buttons`, échelle, badges de format/progression/statut) et **Vue Tableau** (`@tanstack/angular-table`) avec sélection/réorganisation des colonnes visibles et **persistance des largeurs de colonnes** (`BookBrowseColumnWidthPreferenceService`), + préférences distinctes par entité (`ENTITY_VIEW_PREFERENCES` avec surcharges par bibliothèque/étagère).
- **Moteur de recommandations similaires (`service/recommender/`)** : calcule des vecteurs 128 dimensions par feature hashing (`BookVectorService` : titre ×3, auteur ×5, catégorie ×4, série ×6, éditeur ×2, description ×1) + similarité hybride Jaccard/Cosinus (`BookSimilarityService`) → 25 livres similaires stockés dans `similar_books_json`, affichés dans la fiche livre (`GET /api/v1/books/{id}/recommendations`).

### Recherche, Facettes & Tris (`BookSearchSpecification.java`, `BookFacetRegistry.java`, `BookSortRegistry.java`)
- **Recherche textuelle** :
  - Recherche `LIKE` multi-champs sur `title`, `subtitle`, `seriesName`, `isbn13`, `isbn10`, `asin`, `authors.name`, `categories.name`, `tags.name` (`BookSearchSpecification`).
  - Colonne `book_metadata.search_text` normalisée/dénormalisée (`PopulateSearchTextMigration`) pour recherches rapides.
  - **Command Palette globale** (`features/command-palette/`) : recherche instantanée debouncée (min 2 caractères, jusqu'à 50 livres) + navigation rapide vers bibliothèques, étagères, Magic Shelves, pages et actions rapides !
- **30 Facettes Livres (`BookFacetRegistry.java`)** avec logique **`AND` / `OR` / `NOT` (`FacetLogic`)**, filtrage inclusion + exclusion, compteurs par valeur et préférences `visibleFilters` :
  - `author`, `genre`, `tag`, `mood`, `series`, `publisher`, `language`, `narrator`, `file_type` (inclut `PHYSICAL`), `content_rating`, `age_rating`, 7 tranches de notes (`amazon_rating`, `goodreads_rating`, `hardcover_rating`, `ranobedb_rating`, `lubimyczytac_rating`, `audible_rating`, `applebooks_rating`), `page_count`, `match_score` (7 tranches), `published_year`, `library`, `shelf` (intègre aussi les Magic Shelves `magic:<id>` !), `shelf_status` (`shelved`/`unshelved`), `read_status`, `personal_rating`, `file_size`, `comic_character`, `comic_team`, `comic_location`, `comic_creator`.
- **8 Facettes Auteurs (`AuthorFacetRegistry.java`)** : `has_asin`, `has_photo`, `has_description`, `genre`, `language`, `library`, `read_status`, `book_count` (plages numériques).
- **31 Critères de tri Livres (`BookSortRegistry.java`)** : `id`, `addedOn`, `title`, `subtitle`, `seriesName`, `seriesNumber`, `publisher`, `publishedDate`, 12 notes/compteurs de fournisseurs, `narrator`, `pageCount`, `language`, `personalRating`, `lastReadTime`, `readStatus`, `dateFinished`, `authorName`, `authorSortName`, `readingProgress` (max across tous les moteurs/liseuses), **`random` avec graine déterministe** (`md5(id:seed)` permettant de paginer un tri aléatoire sans doublons !).
- **12 Critères de tri Auteurs (`AuthorSortRegistry.java`)** : `id`, `name`, `sortName`, `bookCount`, `seriesCount`, `addedOn`, `lastReadTime`, `personalRating`, moyennes des notes Amazon/Goodreads/Hardcover/RanobeDB.

### Actions par lot (`book-browse-bulk-commands.ts`)
Barre flottante d'actions par lot (avec mode "Tout sélectionner" sur le jeu filtré complet via `GET /api/v1/books/ids`) :
1. Assigner / retirer d'une étagère (ou retirer de toutes les étagères)
2. Modifier le statut de lecture (`ReadStatus`)
3. Éditer métadonnées en bloc (`Edit All`) ou séquentiellement (`Edit One by One`)
4. Récupérer métadonnées automatiquement OU avec options personnalisées
5. Verrouiller / déverrouiller tous les champs OU champs ciblés
6. Restaurer couvertures depuis les fichiers / Générer couvertures personnalisées / Uploader une couverture commune
7. Organiser / déplacer les fichiers selon le pattern (`FileMoverDialog`)
8. Fusionner / attacher des livres comme formats alternatifs (`BookFileAttacher`)
9. Réinitialiser progression Grimmory ou KOReader
10. Supprimer les livres sélectionnés (avec gestion des erreurs partielles `DeleteBooksPartialError`)

---

## 9. Lecteur Ebook / PDF / Comics Intégré

Tous les lecteurs supportent : portée de préférences **Globale ou Par Livre** (`perBookSetting`), sauvegarde automatique de progression, suivi des **sessions de lecture (`ReadingSessionService`)**, **Screen Wake Lock API (`WakeLockService`)** empêchant la mise en veille de l'écran, et barres d'outils auto-masquantes.

### Lecteur Ebook (EPUB, MOBI, AZW/AZW3, FB2 — `features/readers/ebook-reader/`, `EpubReaderController.java`)
- **Moteur** : **Foliate.js** (`assets/foliate/` : `epub.js`, `fb2.js`, `mobi.js`, `fixed-layout.js`, `paginator.js`, `overlayer.js`, `search.js`).
- **Architecture de streaming EPUB ultra-performante** (`EpubReaderController`, `EpubReaderService`, `streaming-loader.js`, `epub-streaming.service.ts`) : au lieu de télécharger un EPUB complet (potentiellement 100+ Mo d'images), le backend expose `GET /api/v1/epub/{bookId}/info` (manifest, spine, TOC, cache Caffeine 50 entrées) et sert chaque ressource interne à la demande via `GET /api/v1/epub/{bookId}/file/{*filePath}` avec MIME précis ! *(Architecture excellente à retenir pour Yolk !)*
- **Modes d'affichage & mise en page** :
  - Flux : **Paginé** (`paginated`) ou **Défilement continu** (`scrolled`), support des EPUB **Fixed-Layout** (`isFixedLayout`).
  - Colonnes : `1` à `10` colonnes max (défaut 2), écart de colonnes `0–50%`, largeur max `400–1600px`, hauteur max `600–2400px`.
  - Typographie : taille `10–32` (défaut 16), interligne `0.8–3.0` (défaut 1.5), justification On/Off, césure (`hyphenate`) On/Off.
  - Polices : `Publisher's` (embarquées), `Serif`, `Sans-Serif`, `Monospace`, `Cursive`, + **Polices personnalisées uploadées par l'utilisateur** (`CustomFontController`, formats `.ttf`, `.otf`, `.woff`, `.woff2`, max 5 Mo/police, max 10 polices/utilisateur).
- **13 Thèmes lecteur** (chacun avec variante **Clair** ET **Sombre** = 26 palettes dans `themes.constant.ts`) : `Default`, `Gray`, `Sepia`, `Crimson`, `Meadow`, `Rosewood`, `Azure`, `Dawnlight`, `Ember`, `Aurora`, `Ocean`, `Mist`, `AMOLED` (noir pur `#000000`).
- **Annotations, Surlignages, Notes & Signets** :
  - Popup de sélection texte : copier, ouvrir lien, rechercher la sélection dans le livre, annoter, ajouter note, supprimer annotation.
  - **4 styles d'annotations** (`highlight`, `underline`, `squiggly`, `strikethrough`) × **5 couleurs** (Yellow, Green, Blue, Pink, Orange) stockées par CFI (`AnnotationEntity`).
  - **Notes ancrées V2** (`BookNoteV2Entity`) avec extrait + texte + 6 couleurs (Amber, Green, Blue, Pink, Purple, Deep Orange), recherche dans les notes.
  - **Signets** (`BookMarkEntity`) par CFI.
- **Navigation, Recherche & Ergonomie** :
  - TOC hiérarchique dépliable avec surbrillance du chapitre courant.
  - **Popover de position** : temps restant dans la section et dans le livre, position section `x/y`, saut à un `%` précis, saut 1re/préc./suiv./dernière section.
  - **Recherche plein texte intra-livre** (≥3 caractères, extraits contextuels, nom de section, barre de progression de la recherche).
  - Zones de clic (30% gauche = préc., 70% droite = suiv., centre = barres), gestes tactiles (swipe, appui long), raccourcis clavier (`←`/`→`, `Space`/`Shift+Space`, `Home`/`End`, `PgUp`/`PgDn`, `T` TOC, `S` recherche, `N` notes, `F` plein écran, `I` mode immersif, `Esc`, `?` aide).
- **TTS** : bien que `foliate/tts.js` soit embarqué dans `assets/foliate/` et que `UserBookFileProgressEntity.ttsPositionCfi` existe côté API/DB (pour clients mobiles), l'UI web n'expose pas encore de bouton TTS actif.

### Lecteur PDF (`features/readers/pdf-reader/`, `PdfReaderController.java`, `PdfAnnotationController.java`)
- **Moteur client** : **`@embedpdf/pdfium` + `@embedpdf/snippet` 2.15.1** (PDFium compilé en WebAssembly multi-thread, nécessitant les headers COOP `same-origin` + COEP `credentialless` injectés par `SharedArrayBufferHeaderFilter.java`).
- **Moteur serveur (complémentaire)** : `PdfReaderService` basé sur `org.grimmory:pdfium4j` natif (extraction nombre de pages, outline/signets PDF, rendu d'images de pages à 200 DPI utilisé notamment par l'API Komga).
- **Double mode lecteur** (`viewerMode: 'book' | 'document'`) :
  - Mode `book` (défaut) : lecteur épuré optimisé lecture avec barres auto-masquantes, thèmes clair/sombre (`isDarkTheme`), spread (`none`/`odd`/`even`), zoom préréglé, défilement vertical/horizontal, cache local navigateur (`CacheStorageService` jusqu'à `pdfCacheSizeInMb`), annotations synchronisées en base (`PdfAnnotationEntity`, 6 couleurs) et signets (`BookMarkEntity.pageNumber`).
  - Mode `document` : vue complète EmbedPDF en iframe avec outils d'édition/annotations PDF complets, rotation, impression et possibilité de **sauvegarder le PDF modifié sur le serveur** (`PUT /api/v1/books/{bookId}/content`, si permission `canEditMetadata`).
- **Recherche plein texte multi-pages** (`embedPdfBook.searchAllPages()`), sidebar outline + signets + liste d'annotations.

### Lecteur Comics / Mangas CBX (`features/readers/cbx-reader/`, `CbxReaderController.java`, `CbxReaderService.java`)
- **Backend** : `CbxReaderService` liste et trie naturellement les images (`jpg, jpeg, png, webp, avif, heic, gif, bmp`), met en cache les métadonnées d'archive (Caffeine 50 entrées, 30 min), et pré-calcule les **dimensions de chaque page** (`GET /api/v1/cbx/{bookId}/page-dimensions` en ne lisant que les 64 premiers Ko des en-têtes d'image!) pour éviter les sauts de mise en page et détecter automatiquement les doubles pages panoramiques !
- **Rendu & Modes** :
  - `CanvasRendererComponent` avec gestion du split de double page (`NO_SPLIT`, `LEFT_PART`, `RIGHT_PART`).
  - **5 modes d'ajustement (`CbxPageFitMode`)** : `FIT_PAGE`, `FIT_WIDTH`, `FIT_HEIGHT`, `ACTUAL_SIZE`, `AUTO`.
  - **3 modes de défilement (`CbxPageScrollMode`)** : `PAGINATED`, `INFINITE` (scroll vertical continu avec fenêtrage DOM), **`LONG_STRIP`** (mode Webtoon).
  - **Simple page / Double page (`SINGLE_PAGE` / `TWO_PAGE`)** avec décalage pair/impair (`EVEN`/`ODD`) et détection automatique des pages paysage affichées seules.
  - **Direction de lecture** : LTR et **RTL (Manga)** (`D`) inversant spreads, flèches et swipes.
  - **3 fonds** (`BLACK`, `GRAY`, `WHITE`).
- **Fonctionnalités avancées** :
  - **Loupe grossissante interactive (`M`)** avec zoom loupe (`+`/`-`) et taille de lentille (`[`/`]`) !
  - **Diaporama / Auto-advance (`P`)** : intervalles `3s`, `5s`, `10s`, `15s`, `30s` (pause automatique à la moindre interaction).
  - Double-clic / double-tap zoom au point cliqué + panoramique au glisser.
  - Préchargement intelligent des pages adjacentes (`preloadAdjacentPages`).
  - **Signets de page** (ruban rouge visuel) + **Notes par page** (6 couleurs, recherche dans la sidebar).
  - **Navigation inter-tomes** : boutons dans le pied de page pour passer directement au tome précédent / suivant de la série !

---

## 10. Lecteur Audio & Streaming

Implémenté dans `AudiobookReaderController.java`, `AudiobookReaderService.java`, `AudioMetadataService.java`, `FileStreamingService.java` et `frontend/src/app/features/readers/audiobook-player/`.
- **Formats & Structures** : `.m4b`, `.m4a`, `.mp3`, `.opus` en **fichier unique** (`/api/v1/audiobooks/{bookId}/stream`) OU **dossier multi-pistes** (`/api/v1/audiobooks/{bookId}/track/{trackIndex}/stream`).
- **Streaming haute performance (`FileStreamingService.java`)** : transfert **zero-copy `FileChannel.transferTo` (sendfile)**, support complet **RFC 7233 HTTP Byte-Range** (`Accept-Ranges: bytes`, `206 Partial Content`, `Content-Range`, `If-Range`), `ETag` + `If-None-Match` (`304 Not Modified`), `HEAD`. Pas de transcodage audio serveur (streaming direct natif).
- **Chapitres & Pistes** : extraction automatique des chapitres M4B (`ffprobe`) et ID3v2 (`CHAP`), ou synthèse depuis les pistes d'un dossier triées naturellement ; tiroir liste des chapitres/pistes avec saut direct et enchaînement automatique des pistes.
- **Contrôles de lecture** : Lecture/Pause, avance/retour rapide **±30s** (`seekRelative`), barre de progression interactive avec affichage bufferisé, contrôle du volume + mute.
- **Vitesse de lecture** : **6 paliers** (`0.5x`, `0.75x`, `1x`, `1.25x`, `1.5x`, `2x`).
- **Minuterie de sommeil (Sleep Timer)** : `15 min`, `30 min`, `45 min`, `60 min`, ou **Fin du chapitre en cours (`End of Chapter`)**, avec **fondu sonore progressif (fade-out) sur les 30 dernières secondes** avant mise en pause !
- **Signets audio** : stockés dans `book_marks` avec `positionMs` + `trackIndex` + titre/notes/couleur, liste consultable dans le lecteur pour sauter à un horodatage exact.
- **Intégration matérielle (MediaSession API)** : contrôles écran verrouillé / Bluetooth / casque (`play`, `pause`, `seekbackward -30s`, `seekforward +30s`, `previoustrack`, `nexttrack`, `seekto`), métadonnées titre/auteur/chapitre courant, pochette et position state.
- **Reprise & Suivi** : sauvegarde périodique + au changement de piste/fermeture (`positionMs` + `trackIndex` + `progressPercent` dans `user_book_file_progress`), enregistrement des **sessions d'écoute** via `AudiobookSessionService` → `reading_sessions` (`bookType = AUDIOBOOK`).

---

## 11. Gestion Podcasts

**Non supporté.**
- Aucune gestion de flux RSS podcast, téléchargement d'épisodes, abonnement ou lecteur podcast dédié dans le code source ni la documentation. Le support audio est strictement dédié aux livres audio (audiobooks).

---

## 12. Suivi de Lecture/Écoute, Statistiques & Social/Journal

### Statuts, Progression, Évaluations & Sessions
- **9 Statuts de lecture (`ReadStatus`)** : `UNREAD`, `READING`, `RE_READING`, `READ`, `PARTIALLY_READ`, `PAUSED`, `WONT_READ`, `ABANDONED`, `UNSET`, avec horodatage `dateFinished` et `readStatusModifiedTime`.
- **Progression multi-niveaux** :
  - Par livre (`UserBookProgressEntity`) + par fichier individuel (`UserBookFileProgressEntity`) permettant de suivre séparément un EPUB et un Audiobook attachés au même livre, tout en exposant un pourcentage agrégé.
  - Réinitialisation indépendante par source (`ResetProgressType`: `BOOKLORE`, `KOREADER`, `KOBO`).
- **Notes personnelles** : note entière par utilisateur (`personalRating`, 1 à 5 étoiles ou sur 10 selon UI, `PUT /api/v1/books/personal-rating` + reset). Synchronisée avec Kobo (`KoboRatingService`).
- **Sessions de lecture & d'écoute (`ReadingSessionController.java`, `ReadingSessionEntity`)** : capture automatique des sessions (type de média, début/fin, durée en secondes + formatée, progression début/fin/delta, emplacements début/fin), consultables dans l'onglet *Reading Sessions* de chaque livre.
- **Objectifs de lecture (Reading Goals)** : **Non supporté** (aucune table/endpoint d'objectif annuel de livres ou pages par jour).
- **Social** : pas de flux d'activité social, ni d'amis/commentaires inter-utilisateurs. Seul partage interne : **étagères et Magic Shelves publiques** (`isPublic=true`), fournisseurs SMTP partagés (`shared=true`), et envoi d'un livre par email.

### Notebook unifié (`NotebookController.java`, `NotebookEntryView.java`, `features/notebook/`)
- Agrège en un seul journal personnel tous les **Surlignages (`HIGHLIGHT`)**, **Notes (`NOTE`)** et **Signets (`BOOKMARK`)** de l'utilisateur à travers toute la bibliothèque.
- Filtrage par livre, par type d'entrée, recherche plein texte, tri, pagination, édition/suppression, et **export complet en Markdown (`notebook-export.md`)**.

### Suite Analytique & Statistiques (`ReadingStatsController`, `LibraryStatsController`, `UserStatsController`, `service/stats/*`, `features/stats/`)
Grimmory dispose d'une suite de statistiques exceptionnellement riche, propulsée par Hibernate 7 Criteria + SQL window functions et rendue avec `@tanstack/charts` + D3 :
- **18 graphiques Statistiques de Lecture (`reading-stats.registry.ts`)** :
  1. `sessionActivity` : Heatmap annuelle d'activité + streaks (série en cours, plus longue série, jours de lecture)
  2. `personalRating` : Distribution des notes personnelles
  3. `readStatus` : Répartition par statut de lecture
  4. `sessionTimeline` : Timeline horaire hebdomadaire des sessions
  5. `readingByGenre` : Temps passé par genre
  6. `booksFinished` : Livres terminés par mois
  7. `favoriteDays` : Jours préférés de la semaine (filtrable année/mois)
  8. `readingClock` : Horloge circadienne 24h des créneaux de lecture (filtrable année/jour)
  9. `readingDropOff` : Courbe d'abandon (où l'utilisateur s'arrête sur les livres non terminés)
  10. `ratingsByLength` : Notes moyennes selon la longueur des livres
  11. `daysToFinish` : Distribution du nombre de jours pour finir un livre
  12. `ratingComparison` : Comparaison notes personnelles vs notes communautaires (Goodreads/Amazon/etc.)
  13. `booksAddedVsFinished` : Courbe cumulative livres ajoutés vs terminés (évolution du backlog / TBR)
  14. `seriesProgress` : Avancement global des séries
  15. `ratingsByDecade` : Notes par décennie de publication
  16. `bookFlow` : Diagramme de flux Sankey (année/statut/notes)
  17. **`readingHabits` (Radar 8 axes, `ReadingProfile.java`)** : `consistency` (variance des écarts entre fins de livres via SQL `LAG()`), `multitasking`, `completionism`, `exploration`, `organization`, `intensity`, `methodology` (score `seriesOrderScore()` vérifiant si l'utilisateur lit ses séries dans l'ordre !), `momentum`.
  18. **`readingDna` (Radar 8 axes, `ReadingProfile.java`)** : `adventurous`, `perfectionist`, `intellectual`, `emotional`, `patient`, `social`, `nostalgic`, `ambitious`.
- **6 graphiques Statistiques de Bibliothèque (`library-stats.registry.ts`)** : formats (`bookFormats`), langues (`languages`), score de métadonnées (`metadataScore`), tranches de nombre de pages (`pageCount`), frise chronologique de publication (`publicationTimeline`), Top 10 (`topItems` par auteur, genre, tag, mood, série, éditeur — mesuré par nombre de livres, livres lus ou note).
- **11 endpoints dédiés Statistiques d'Écoute Audiobooks (`UserStatsController.java` `/api/v1/user-stats/listening/*`)** : `heatmap/monthly`, `weekly-trend`, `completion`, `monthly-pace`, `finish-funnel` (25%/50%/75%/terminé), `peak-hours`, `favorite-days`, `genres`, `authors`, `session-scatter`, `longest-books` (+ `page-turner-scores`, `completion-race`, `book-timeline`, `reading/speed` côté lecture).
- Personnalisation du layout de la page stats (masquer/réordonner les cartes).

---

## 13. Synchronisation Liseuses, Protocoles & Écosystème Externe

### Synchronisation Kobo complète (`KoboController.java`, 18 services dans `service/kobo/`)
API émulant le Kobo Store sur `/api/kobo/{token}/v1/...` :
- **Authentification par jeton URL personnel** (`KoboAuthFilter`, `PUT /api/v1/kobo-settings/token`) configuré dans `api_endpoint` du fichier `Kobo eReader.conf` de la liseuse.
- **Sync incrémentale par snapshots** (`KoboLibrarySnapshotService`, `KoboLibrarySyncService`) : maintient des instantanés (`kobo_library_snapshot`, `kobo_library_snapshot_book`, `kobo_removed_books_tracking`) + header `X-Kobo-SyncToken` pour ne pousser que les ajouts, modifications de métadonnées/fichiers et suppressions de l'étagère `Kobo` de l'utilisateur.
- **Proxy transparent vers le vrai Kobo Store (`KoboServerProxy.java`)** : si `forwardToKoboStore=true`, relaie les requêtes inconnues, le profil, les deals et les achats Kobo officiels vers `https://storeapi.kobo.com` et `cdn.kobo.com`, fusionnant les livres Kobo achetés et les livres Grimmory sur la même liseuse !
- **Conversions automatiques à la volée (`KoboSettings.java`)** :
  - **EPUB → KEPUB** via binaire `kepubify` (`convertToKepub`, `conversionLimitInMb`, option `--hyphenate` `forceEnableHyphenation`).
  - **CBZ/CBR/CB7 → EPUB → KEPUB** (`CbxConversionService`, `convertCbxToEpub`, `conversionLimitInMbForCbx`, compression JPEG `conversionImageCompressionPercentage` défaut 85%, templates FreeMarker dans `resources/templates/epub/`).
- **Traduction bidirectionnelle exacte des positions (`KoboSpanMapExtractionService`, `KoboSpanMapService`, `KoboBookmarkLocationResolver`)** : extrait l'index complet des balises `koboSpan` lors de la conversion KEPUB (`kobo_span_map`) et le croise avec `EpubCfiService` + `contentSourceProgressPercent` pour synchroniser la position **au paragraphe près** entre le lecteur web Foliate, Kobo et KOReader !
- **Seuils & Automatisation** : seuils configurables `progressMarkAsReadingThreshold` et `progressMarkAsFinishedThreshold`, option `autoAddToShelf` (`KoboAutoShelfService` via `BookAddedEventListener` ajoutant automatiquement tout nouveau livre compatible à l'étagère Kobo), synchronisation des **évaluations 1–5 étoiles** depuis la Kobo (`POST /v1/products/{bookId}/rating/{rating}` → `KoboRatingService`), et propagation asynchrone vers **Hardcover**.

### Synchronisation KOReader (`KoreaderController.java`, `KoreaderService.java`, `EpubCfiService.java`)
- Implémente le serveur de synchronisation officiel KOReader (`/api/koreader/users/auth`, `/users/create`, `/syncs/progress`, `/syncs/progress/{bookHash}`).
- Identifiants dédiés par utilisateur (`koreader_user`, hash MD5 pour compatibilité protocole, toggle `syncEnabled`).
- Correspondance des livres par **KOReader Partial MD5** (`FileFingerprint`, vérifiant `currentHash`, `initialHash` et `altFormatCurrentHash`).
- **Convertisseur bidirectionnel EPUB CFI ↔ KOReader XPointer (`EpubCfiService.java`, `CfiConverter`)** : permet la synchronisation croisée entre le lecteur web Grimmory et KOReader (y compris XPointer ranges) + propagation asynchrone vers Hardcover !

### Serveur OPDS 1.2 (`OpdsController.java`, `OpdsFeedService.java`, `OpdsUserV2Controller.java`)
- Activé globalement (`opds_server_enabled`), authentification HTTP Basic via comptes dédiés `opds_user_v2` (multi-identifiants par utilisateur, hash BCrypt, chacun doté de son propre **`OpdsSortOrder`** parmi 9 tris : `RECENT`, `TITLE_ASC/DESC`, `AUTHOR_ASC/DESC`, `SERIES_ASC/DESC`, `RATING_ASC/DESC`).
- Flux de navigation & acquisition Atom/OPDS (`/api/v1/opds`) : Root, All Books (`/catalog`, paginé 50/max 100), Recently Added (`/recent`), Libraries (`/libraries`), Shelves (`/shelves`), **Magic Shelves (`/magic-shelves`)**, Authors (`/authors`), Series (`/series`), **Surprise Me (`/surprise`, sélection aléatoire)**, OpenSearch (`/search.opds`, public), téléchargement (`/{bookId}/download`) et couverture (`/{bookId}/cover`). Respecte les bibliothèques assignées et les restrictions de contenu.

### API Compatible Komga (`KomgaController.java`, `KomgaService.java`, `KomgaCleanBeanPropertyWriter.java`)
- Activée via `komga_api_enabled`, exposée sous `/komga/api/v1/*` et `/komga/api/v2/users/me`, authentifiée par les comptes OPDS Basic Auth.
- Endpoints : `/v1/libraries`, `/v1/series` (séries virtuelles construites depuis `seriesName`, avec option `komga_group_unknown` regroupant ou séparant les tomes isolés), `/v1/series/{id}/books`, `/v1/books`, `/v1/books/{id}/pages`, **`/v1/books/{id}/pages/{pageNumber}`** (stream réel des pages CBX **et** PDF via PDFium, avec conversion PNG optionnelle `?convert=png` !), `/v1/books/{id}/file`, thumbnails, `/v1/collections` (expose les Magic Shelves), `/v2/users/me`.
- **Komga Clean Mode (`?clean` / `?clean=true`)** : sérialiseur Jackson custom (`KomgaCleanBeanPropertyWriter`) avec `ThreadLocal` qui retire tous les champs `*Lock`, les `null` et tableaux vides pour alléger fortement les payloads mobiles !
- Compatible Mihon/Tachiyomi, Koma, Komelia, Tachidesk/Suwayomi, TachiyomiSY/J2K. *(Limite : pas de synchronisation de progression de lecture depuis les clients Komga.)*

### Synchronisation Hardcover (`HardcoverSyncService.java`, `HardcoverSyncSettingsController.java`)
- Clé API personnelle par utilisateur (`hardcoverApiKey`, `hardcoverSyncEnabled`) stockée dans `kobo_user_settings` / `user_settings`.
- Synchronisation asynchrone (`@Async`) vers l'API GraphQL `api.hardcover.app/v1/graphql` déclenchée depuis la lecture web, Kobo et KOReader : résout le livre/édition par `hardcoverBookId` ou ISBN-13/10, convertit le `%` en pages, crée `user_book` s'il n'existe pas, passe en *Currently Reading* (status 2) ou *Read* (status 3 si `>= 99%`, sans écraser une date de fin existante).

### Email / Send-to-Kindle V2 (`SendEmailV2Controller.java`, `EmailProviderV2Controller.java`, `EmailRecipientV2Controller.java`)
- Multi-fournisseurs SMTP (`host`, `port`, `username`, `password`, `fromAddress`, `auth`, `startTls`, `defaultProvider`), avec flag **`shared=true`** permettant à un admin de partager un serveur SMTP avec tous les utilisateurs (chacun pouvant choisir son fournisseur par défaut via `user_email_provider_preference`).
- Multi-destinataires par utilisateur (`email_recipient_v2`, ex. adresse `@kindle.com`, email personnel, proche) avec destinataire par défaut.
- **Envoi en 1 clic (`POST /api/v1/email/book/{bookId}`)** ou envoi personnalisé avec choix fournisseur/destinataire/fichier spécifique (`POST /api/v1/email/book`), exécuté en arrière-plan sur virtual thread avec notifications WebSocket et entrée d'audit `BOOK_SENT`.

### API Mobile / App dédiée (`org.booklore.app.controller.*` — `/api/v1/app/*`)
8 contrôleurs dédiés légers pour l'application mobile officielle Grimmory :
- `/api/v1/app/books` (liste paginée, `/ids`, détail, `/progress` GET/PUT, `/search`, `/continue-reading`, `/continue-listening`, `/recently-added`, `/recently-scanned`, `/status`, `/rating`, `/random`), `/authors`, `/series`, `/libraries`, `/shelves` (+ `/magic`), `/filter-options`, `/notebook`, `/users/me`.
- Flux OIDC mobile dédié : `POST /api/v1/auth/oidc/mobile/callback` + deep link `grimmory://oauth2-callback`.

---

## 14. Utilisateurs, Authentification, Permissions & Sécurité

### Méthodes d'authentification (`SecurityConfig.java`, `AuthenticationController.java`, `OidcAuthController.java`)
1. **Authentification locale JWT + Refresh Token** :
   - Mots de passe hachés en **BCrypt**, premier compte créé via assistant `/setup` (`SetupController`), flag `isDefaultPassword` forçant le changement de mot de passe (`/change-password`).
   - **JWT HMAC (Nimbus JOSE JWT)** signé avec un secret généré et persisté en base (`jwt_secret`, min 32 octets), durée de validité **2 heures** (`accessTokenExpirationMs`), scope `api`.
   - **Refresh tokens** persistés en base (`refresh_token`) avec révocation explicite au logout (`POST /api/v1/auth/logout`).
2. **OIDC complet (Authelia, Authentik, Pocket ID, Keycloak, etc.)** (`config/security/oidc/`, `service/oidc/`) :
   - Authorization Code + PKCE (`codeVerifier`) + `state` + `nonce` + validation JWKS.
   - Auto-provisioning des utilisateurs (`oidc_auto_provision_details` : permissions par défaut, bibliothèques par défaut, liaison de comptes locaux existants par email/username).
   - **Group Mapping OIDC (`OidcGroupMappingController.java`)** : associe les groupes du claim IdP à `isAdmin`, liste de permissions et liste d'IDs de bibliothèques, avec modes de synchro (`oidc_group_sync_mode`).
   - **Mode OIDC-Only (`oidc_force_only_mode`)** : désactive le login local, avec coupe-circuit d'urgence par variable d'environnement `FORCE_DISABLE_OIDC=true`.
   - **Back-Channel Logout (OIDC 1.0)** (`POST /api/v1/auth/oidc/backchannel-logout`) : valide le `logout_token` JWT, protège contre le rejeu via cache Caffeine de JTI (1h), révoque `OidcSessionEntity` & `RefreshTokenEntity`, et pousse un événement WebSocket **`SESSION_REVOKED`** aux clients connectés !
   - **Outil de diagnostic OIDC intégré** (`POST /api/v1/settings/oidc/test` via `OidcDiagnosticService`) : vérifie Discovery document, authorization/token endpoints, JWKS URI.
3. **Remote Auth / Forward Auth (Reverse Proxy)** (`GET /api/v1/auth/remote`, `application.yaml` L13-21, `docs/forward-auth-with-proxy.md`) :
   - Activé via `REMOTE_AUTH_ENABLED=true`, lit les en-têtes configurables (`Remote-User`, `Remote-Name`, `Remote-Email`, `Remote-Groups`), délimiteur regex configurable, groupe admin (`REMOTE_AUTH_ADMIN_GROUP`), création automatique d'utilisateurs (`REMOTE_AUTH_CREATE_NEW_USERS`).
4. **Authentifications protocolaires isolées** : **11 `SecurityFilterChain` ordonnées** (OPDS Basic, Komga Basic, KOReader headers, Kobo token URL, JWT en query param uniquement pour médias/polices/streaming EPUB/audio/téléchargements, WebSocket STOMP auth interceptor, API JWT, ressources statiques).

### Liste exhaustive des 27 Permissions Granulaires (`UserPermission.java`, `UserPermissionsEntity.java`)
1. `IS_ADMIN` (`permission_admin`) — Accès administrateur total
2. `CAN_UPLOAD` (`permission_upload`) — Uploader des livres
3. `CAN_DOWNLOAD` (`permission_download`) — Télécharger des livres / imprimer PDF
4. `CAN_EDIT_METADATA` (`permission_edit_metadata`) — Éditer métadonnées / couvertures / auteurs / remplacer PDF
5. `CAN_MANAGE_LIBRARY` (`permission_manipulate_library`) — Créer/modifier/supprimer/scanner bibliothèques, livres physiques, doublons, attacher/détacher fichiers
6. `CAN_SYNC_KOREADER` (`permission_sync_koreader`) — Synchroniser KOReader (& Hardcover)
7. `CAN_SYNC_KOBO` (`permission_sync_kobo`) — Synchroniser Kobo (& Hardcover)
8. `CAN_EMAIL_BOOK` (`permission_email_book`) — Envoyer des livres par email & gérer providers/recipients
9. `CAN_DELETE_BOOK` (`permission_delete_book`) — Supprimer des livres/fichiers/auteurs
10. `CAN_ACCESS_OPDS` (`permission_access_opds`) — Accéder à OPDS/Komga & gérer ses comptes OPDS
11. `CAN_MANAGE_METADATA_CONFIG` (`permission_manage_metadata_config`) — Configurer providers, règles de refresh, poids de score, patterns de nommage
12. `CAN_ACCESS_BOOKDROP` (`permission_access_bookdrop`) — Accéder et finaliser BookDrop
13. `CAN_ACCESS_LIBRARY_STATS` (`permission_access_library_stats`) — Voir les statistiques de bibliothèque
14. `CAN_ACCESS_USER_STATS` (`permission_access_user_stats`) — Voir ses statistiques de lecture/écoute
15. `CAN_ACCESS_TASK_MANAGER` (`permission_access_task_manager`) — Lancer/annuler/planifier les tâches système
16. `CAN_MANAGE_GLOBAL_PREFERENCES` (`permission_manage_global_preferences`) — Modifier les préférences globales (recadrage, reco, tailles limites)
17. `CAN_MANAGE_ICONS` (`permission_manage_icons`) — Uploader/supprimer des icônes SVG personnalisées
18. `CAN_MANAGE_FONTS` (`permission_manage_fonts`) — Uploader/gérer des polices personnalisées
19. `CAN_BULK_AUTO_FETCH_METADATA` — Fetch auto métadonnées en lot
20. `CAN_BULK_CUSTOM_FETCH_METADATA` — Fetch personnalisé métadonnées en lot
21. `CAN_BULK_EDIT_METADATA` — Édition métadonnées en lot + Metadata Manager + upload couverture en lot
22. `CAN_BULK_REGENERATE_COVER` — Régénération/génération de couvertures en lot
23. `CAN_MOVE_ORGANIZE_FILES` — Déplacer/organiser les fichiers en lot
24. `CAN_BULK_LOCK_UNLOCK_METADATA` — Verrouiller/déverrouiller les métadonnées en lot
25. `CAN_BULK_RESET_BOOKLORE_READ_PROGRESS` — Réinitialiser progression Grimmory en lot
26. `CAN_BULK_RESET_KOREADER_READ_PROGRESS` — Réinitialiser progression KOReader en lot
27. `CAN_BULK_RESET_BOOK_READ_STATUS` — Réinitialiser statut de lecture en lot

### Contrôle d'accès, Restrictions de contenu & Défenses Sécurité
- **Contrôle d'accès AOP** : annotations `@CheckBookAccess` (`BookAccessAspect`) et `@CheckLibraryAccess` (`LibraryAccessAspect`) + `@PreAuthorize("@securityUtil....")` vérifiant les bibliothèques assignées (`user_library_mapping`) et les restrictions.
- **Restrictions de contenu par utilisateur (`ContentRestrictionController`, `ContentRestrictionService`)** :
  - 5 types (`CATEGORY`, `TAG`, `MOOD`, `CONTENT_RATING`, `AGE_RATING`) × 2 modes (`EXCLUDE` liste noire, `ALLOW_ONLY` liste blanche).
  - Pour `AGE_RATING`, applique le plafond le plus strict (`book.ageRating < maxAgeRating`).
  - Appliqué de manière transverse sur le catalogue web, la recherche, OPDS et l'API Komga.
- **Rate limiting anti-bruteforce (`AuthRateLimitService.java`)** : max **5 échecs par 15 minutes** (cache Caffeine) par **IP**, par **nom d'utilisateur normalisé**, ET par **IP sur `/refresh`**, avec journalisation d'audit dédiée (`LOGIN_RATE_LIMITED`, `REFRESH_RATE_LIMITED`).
- **Protection SSRF native Spring Boot 4 (`RestClientConfig.java`, `application.yaml`)** : filtre `InetAddressFilter` bloquant multicast et **29 plages IPv4/IPv6 privées/réservées** (RFC 1918, 6890, loopback, link-local, CG-NAT, ULA...) sur `RestClient`/`RestTemplate` par défaut, avec bean `@Qualifier("oidc")` débrayable uniquement via `OIDC_ALLOW_UNSAFE_HOSTS=true` pour IdP auto-hébergé sur LAN.
- **En-têtes de sécurité HTTP** : `Referrer-Policy: strict-origin-when-cross-origin`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` (API) / `SAMEORIGIN` (static), COOP/COEP (`SharedArrayBufferHeaderFilter`), CORS configurable (`ALLOWED_ORIGINS`), parsing XML sécurisé (`SecureXmlUtils` contre XXE).

---

## 15. Notifications, Tâches de Fond & Automatisation Système

### Gestionnaire de tâches (`TaskController.java`, `TaskService.java`, `TaskCronService.java`, `task/tasks/`)
- Exécution asynchrone, annulation en cours (`TaskCancellationManager`), historique persistant en base (`tasks` : statut `IN_PROGRESS`/`CANCELLED`/`COMPLETED`/`FAILED`, `%` de progression, message, `errorDetails`, `taskOptions` JSON), et **planification Cron 6-champs dynamique en base (`task_cron_configuration`)** exécutée sur `SimpleAsyncTaskScheduler` en virtual threads !
- **7 types de tâches système (`TaskType.java`)** :
  1. `REFRESH_LIBRARY_METADATA` (`LibraryRescanTask`) — Relit les métadonnées depuis les fichiers (annulable, manuel).
  2. `SYNC_LIBRARY_FILES` (`LibraryScanTask`) — Scanne toutes les bibliothèques pour détecter ajouts/suppressions (**cron supporté**).
  3. `BOOKDROP_PERIODIC_SCANNING` (`BookdropPeriodicScanTask`) — Rescan périodique du dossier BookDrop (**cron supporté**).
  4. `UPDATE_BOOK_RECOMMENDATIONS` (`BookRecommendationUpdaterTask`) — Recalcule les embeddings 128-dim et les 25 livres similaires par livre par lots de 500 (**cron supporté**, progression temps réel).
  5. `CLEANUP_DELETED_BOOKS` (`DeletedBooksCleanupTask`) — Purge définitivement les livres soft-deleted (en cron : > 7 jours ; à la demande : tous ; **cron supporté**).
  6. `CLEANUP_TEMP_METADATA` (`TempFetchedMetadataCleanupTask`) — Purge les anciens jobs/propositions de fetch métadonnées (en cron : > 3 jours ; à la demande : tous ; **cron supporté**).
  7. `REFRESH_METADATA_MANUAL` (`RefreshMetadataTask`) — Rafraîchissement métadonnées en ligne sur une sélection de livres (annulable, async).
- **2 Tâches `@Scheduled` fixes** :
  - `LibraryHealthService.checkAndBroadcast()` : vérifie l'accessibilité disque des bibliothèques toutes les **30 secondes** et diffuse les changements sur `/topic/library-health`.
  - `OidcSessionCleanupService.cleanupOidcSessions()` : toutes les **24 heures**, supprime les sessions OIDC révoquées (> 7 jours) et expirées (> 30 jours).

### Temps réel WebSocket STOMP (`WebSocketConfig.java`, `NotificationService.java`, `Topic.java`)
- Protocole **STOMP sur WebSocket** (`/ws`, authentifié via `WebSocketAuthInterceptor`), buffers limités (`512KB` send, `128KB` message), envoi ciblé par utilisateur (`convertAndSendToUser`) ou par **ensemble de permissions** (`sendMessageToPermissions` via Criteria query sur `UserPermissionsEntity` !).
- **12 Topics / Queues temps réel (`Topic.java`)** :
  - `/queue/book-add`, `/queue/book-update`, `/queue/books-cover-update`, `/queue/books-remove`
  - `/queue/book-metadata-update`, `/queue/book-metadata-batch-update`, `/queue/book-metadata-batch-progress`
  - `/queue/bookdrop-file`
  - `/queue/log` (notifications toast/journal `INFO`/`WARN`/`ERROR`)
  - `/queue/task-progress` (barres de progression des tâches)
  - `/topic/library-health` (santé des dossiers bibliothèques)
  - `/queue/session-revoked` (déconnexion forcée instantanée suite à Back-Channel Logout OIDC)
- **Canaux de notification externes** (Discord, Telegram, Pushover, Apprise, webhooks sortants) : **Non supporté** (notifications uniquement in-app via WebSocket + email d'envoi de livres).

---

## 16. Administration, Configuration, Sauvegardes & Observabilité

### Liste exhaustive des 28 `AppSettingKey` (Globaux, `app_settings`)
- **Admin uniquement (12 clés)** : `oidc_provider_details`, `oidc_provider_client_secret` (privé), `oidc_redirect_uris` (privé), `oidc_enabled`, `oidc_auto_provision_details` (privé), `oidc_session_duration_hours`, `oidc_group_sync_mode`, `oidc_force_only_mode`, `kobo_settings`, `opds_server_enabled`, `komga_api_enabled`, `komga_group_unknown`.
- **Admin ou `MANAGE_METADATA_CONFIG` (10 clés)** : `library_metadata_refresh_options`, `metadata_provider_settings` (privé — contient clés API/cookies), `metadata_match_weights`, `metadata_persistence_settings_v2`, `metadata_public_reviews_settings`, `metadata_download_on_bookdrop`, `metadata_provider_specific_fields`, `quick_book_match`, `upload_file_pattern`, `move_file_pattern`.
- **Admin ou `MANAGE_GLOBAL_PREFERENCES` (5 clés)** : `cover_cropping_settings`, `auto_book_search`, `similar_book_recommendation`, `pdf_cache_size_in_mb`, `max_file_upload_size_in_mb`.
- **Général (2 clés)** : `sidebar_library_sorting`, `sidebar_shelf_sorting`.
- Endpoints : `GET /api/v1/public-settings` (settings publics pré-login, ex. OIDC activé), `GET/PUT /api/v1/settings`.

### Liste exhaustive des 21 `UserSettingKey` (Par utilisateur, `user_settings`)
`perBookSetting`, `pdfReaderSetting`, `newPdfReaderSetting`, `epubReaderSetting`, `ebookReaderSetting`, `cbxReaderSetting`, `sidebarLibrarySorting`, `sidebarShelfSorting`, `sidebarMagicShelfSorting`, `entityViewPreferences`, `tableColumnPreference`, `dashboardConfig`, `filterMode`, `filterSortingMode`, `metadataCenterViewMode`, `enableSeriesView`, `hardcoverApiKey`, `hardcoverSyncEnabled`, `autoSaveMetadata`, `visibleFilters`, `visibleSortFields`. *(Plus les colonnes directes sur `users` : `locale`, `theme`, `themeAccent`, `themeSyncEnabled`, `uiFont`.)*

### Variables d'environnement clés (`application.yaml`, `Dockerfile`, `README.md`)
`USER_ID`, `GROUP_ID`, `APP_USER`, `TZ`, `SERVER_PORT` (`BOOKLORE_PORT`), `APP_PATH_CONFIG`, `APP_BOOKDROP_FOLDER`, `DATABASE_URL` / `DATABASE_HOST` / `DATABASE_PORT` / `DATABASE_NAME` / `DATABASE_USERNAME` / `DATABASE_PASSWORD`, `DISK_TYPE` (`LOCAL`/`NETWORK`), `API_DOCS_ENABLED`, `ALLOWED_ORIGINS`, `FORCE_DISABLE_OIDC`, `OIDC_ALLOW_UNSAFE_HOSTS`, `REMOTE_AUTH_*` (8 vars), `ROOT_LOG_LEVEL`, `LOG_LEVEL`, `HIBERNATE_SLOW_QUERY_MS`, `HIBERNATE_STATISTICS`, `HIBERNATE_METRICS_LOG_LEVEL`, `JDK_JAVA_OPTIONS` (heap dump OOM optionnel).

### Journal d'Audit, Observabilité, Santé & Sauvegardes
- **Journal d'Audit complet (`AuditLogController`, `AuditService`, `GeoIpService`)** :
  - **48 actions tracées (`AuditAction.java`)** : auth locale & OIDC (succès/échecs/rate-limit/logout/backchannel-logout/provisioning/linking), CRUD utilisateurs/mots de passe/permissions/group-mappings, bibliothèques/scans/naming patterns, uploads/suppressions/envois/fusions/détachements de livres, métadonnées livres & auteurs, settings, tâches, étagères/Magic Shelves, providers email, comptes OPDS.
  - Filtres par action, utilisateur, plage de dates, auto-refresh dans l'UI, code couleur par sévérité, et **résolution automatique du pays de l'IP via `ip-api.com`** (mise en cache mémoire, ignore les IP privées/locales).
- **Observabilité & Santé** :
  - `GET /api/v1/healthcheck` (utilisé par le `HEALTHCHECK` Docker toutes les 60s).
  - `GET /api/v1/libraries/health` + monitoring disque temps réel (30s).
  - `GET /api/v1/version` & `/api/v1/version/changelog` (`VersionService.java` : interroge les releases GitHub de Grimmory pour vérifier les mises à jour et afficher le changelog depuis la version installée).
  - `RequestLoggingFilter` configurable + journalisation automatique des requêtes Hibernate lentes (> 500ms) + Spring Boot Actuator inclus.
  - Documentation OpenAPI interactive **Scalar** (`/api/docs` & `/api/openapi.json`) activable via `API_DOCS_ENABLED=true`.
- **Migrations applicatives Java (`service/migration/`)** : en plus de Flyway SQL, 11 migrations Java idempotentes tracées dans `app_migration` (génération hash couvertures, migration progression vers `user_book_file_progress`, séparation secret OIDC, peuplement `author.sort_name`, redimensionnement vignettes, calcul scores métadonnées, peuplement `search_text`, etc.).
- **Sauvegardes intégrées** : **Non supporté** côté application (pas d'export/dump DB ni de backup planifié dans l'UI ; la sauvegarde se fait au niveau MariaDB + volume `/app/data`).

---

## 17. Expérience Utilisateur, UI/UX, Internationalisation & Accessibilité

- **Thématisation riche (`theme-registry.ts`, `app-state.model.ts`, `favicon-service.ts`)** :
  - **13 thèmes applicatifs** : `grimmory`, `cobalt`, `ember`, `crimson`, `rose`, `forest`, `meadow`, `teal`, `lagoon`, `violet`, `fuchsia`, `slate`, `custom`.
  - **17 couleurs d'accent primaires** pour le mode `custom` (`red`, `orange`, `amber`, `yellow`, `lime`, `green`, `emerald`, `teal`, `cyan`, `sky`, `blue`, `indigo`, `violet`, `purple`, `fuchsia`, `pink`, `rose`).
  - Modes **Clair / Sombre / Système** (`APPEARANCE_OPTIONS`) + **Mode Sombre OLED** (`oledDarkMode`).
  - **Synchronisation du thème entre appareils** (`themeSyncEnabled`, persisté en base sur `users`).
  - **Favicon SVG dynamique** (`FaviconService`) dont le dégradé se met à jour en temps réel selon la couleur d'accent choisie !
- **Personnalisation poussée** :
  - **Icônes SVG personnalisées** (`IconController`, `IconService`, `custom-icons.mdx`) : picker combinant **Lucide Icons** + **Custom SVGs** (collage de code SVG brut jusqu'à 1 Mo, stockés sur `/app/data/icons/svg/`, drag-and-drop vers zone de suppression) applicables aux bibliothèques, étagères et Magic Shelves.
  - **Polices personnalisées** pour le lecteur EPUB (`.ttf`/`.otf`/`.woff`/`.woff2`, 5 Mo max, 10 par utilisateur).
  - **Tri indépendant** des bibliothèques, étagères et Magic Shelves dans la barre latérale ; choix d'affichage du Metadata Center en page dédiée (`route`) ou tiroir/dialog ; masquage des filtres et tris non utilisés (`visibleFilters`, `visibleSortFields`).
- **Internationalisation (i18n)** : propulsée par **Transloco** + **Crowdin** (`crowdin.yml`) avec **23 langues** dans `frontend/src/i18n/` : `ca`, `cs`, `da`, `de`, `en`, `es`, `fr`, `hr`, `hu`, `id`, `it`, `ja`, `ko`, `nl`, `pl`, `pt`, `ru`, `sk`, `sl`, `sv`, `uk`, `zh` (locale persistée sur le profil utilisateur `users.locale`).
- **PWA & Responsive** : `@angular/service-worker` (`ngsw-config.json` avec stratégie `freshness`, exclusion `/api/**`, `/komga/**`, `/assets/embedpdf-frame.html`) + `manifest.webmanifest` complet (icônes maskable 72px → 512px + SVG, `display: standalone`), topbar mobile dédiée (`layout-mobile-topbar`) et adaptations tactiles dans tous les lecteurs.
- **Accessibilité** :
  - **Police UI accessible Atkinson Hyperlegible** intégrée en 1 clic (`uiFont: 'default' | 'atkinson'`, `ui-font.model.ts`).
  - Nouveaux composants basés sur **`@angular/aria`** + `@angular/cdk/a11y` (focus trap, navigation clavier complète dans la Command Palette, contraste WCAG AA documenté dans `frontend/DEVELOPMENT.md`).
- **Raccourcis clavier** : Command Palette globale, raccourcis dédiés et modales d'aide `?` dans le lecteur Ebook et le lecteur CBX, interception clavier personnalisée dans le lecteur PDF.

---

## 18. Particularités Uniques & Fonctionnalités "Pépites" / Cachées dans le code

Voici les fonctionnalités distinctives ou peu visibles dans la communication standard qui ont été révélées par l'inspection directe du code source :

1. **Traduction géométrique exacte de position entre 3 moteurs de lecture incompatibles (`KoboSpanMapExtractionService` + `EpubCfiService`)** : lors de la conversion KEPUB, Grimmory indexe tous les `koboSpan` dans `kobo_span_map` (JSON) et les combine avec son propre convertisseur **EPUB CFI ↔ KOReader XPointer** + `contentSourceProgressPercent` (pourcentage intra-chapitre). Résultat : reprise quasi exacte entre le lecteur web Foliate, une liseuse Kobo et KOReader !
2. **Streaming EPUB ressource par ressource (`/api/v1/epub/{bookId}/file/{*filePath}`)** : associé à `assets/foliate/streaming-loader.js`, évite de télécharger l'archive EPUB entière dans le navigateur (gain énorme sur les romans illustrés/mangas EPUB de 50–500 Mo).
3. **Profil psychologique & habitudes de lecture calculés en SQL pur (`ReadingProfile.java`)** : utilise les **fonctions de fenêtrage SQL (`LAG()`, `PARTITION BY`) via Hibernate 7 Criteria API** pour calculer deux radars 8 axes (*Reading DNA* & *Reading Habits*), incluant un **`seriesOrderScore()`** qui mesure si l'utilisateur lit ses tomes de séries dans l'ordre chronologique et une mesure statistique de régularité (coefficient de variation des écarts entre dates de fin) !
4. **Règles de Magic Shelves composites sur l'intégrité des séries (`BookRuleEvaluatorService.java`)** : permet de créer en un clic des étagères dynamiques *"Tomes manquants / trous dans mes séries"* (`seriesGaps: any_gap / missing_first / missing_latest / duplicate_number`), *"Prochain tome non lu de chaque série"* (`seriesPosition: next_unread`), ou *"Livres sans dessinateur/coloriste/couverture"* (`metadataPresence`).
5. **Catalogue de livres physiques + Import ISBN en masse compatible scanneur code-barres** (`PhysicalBookService` + `isbn-lookup` + import `.csv`/`.tsv`/`.txt` avec déduplication et annulation en direct).
6. **Générateur procédural de couvertures Java2D haute définition (`CoverImageGenerator.java`)** : rendu supersamplé 2x (`2400×3200` downscalé à `1200×1600`, ou `1200×1200` carré audiobook) avec palettes déterministes, effet bokeh, grain de texture, cadres typographiques et vignettage, + **Smart Cover Cropping** évitant les zones unies des webtoons.
7. **Conversion CBX (CBZ/CBR/CB7) → EPUB → KEPUB à la volée pour Kobo** (`CbxConversionService` avec templates FreeMarker + recompression JPEG configurable), permettant de lire ses mangas/BD sur Kobo sans conversion manuelle préalable.
8. **Audio Absorption en mode `BOOK_PER_FOLDER`** (`BookGroupingService`) : un sous-dossier `audiobook/` placé sous le dossier d'un ebook est automatiquement fusionné dans le même livre logique multi-format (ebook + audiobook liés, avec double couverture indépendante livre/audio !).
9. **Komga API "Clean Mode" (`?clean`)** (`KomgaCleanBeanPropertyWriter.java`) : modificateur Jackson `ThreadLocal` retirant tous les champs `*Lock`, `null` et listes vides pour réduire la bande passante des clients mangas mobiles (Mihon, Koma, Komelia), avec streaming réel des pages CBX et **PDF** (rendues côté serveur par `pdfium4j` natif).
10. **Loupe grossissante interactive (`M`, `+`/`-`, `[`/`]`) & Diaporama (`P`)** dans le lecteur CBX + **pré-lecture des en-têtes 64 Ko** pour calculer toutes les dimensions de pages d'un CBR/CB7 sans décompresser les images !
11. **Double mode lecteur PDF (`book` vs `document`) basé sur `@embedpdf/pdfium` WASM** avec headers `SharedArrayBufferHeaderFilter` (COOP/COEP), mise en cache navigateur (`CacheStorageService`), et sauvegarde directe d'un PDF annoté sur le disque serveur (`PUT /api/v1/books/{bookId}/content`).
12. **Extracteur de métadonnées par pattern de nom de fichier avec sandbox anti-ReDoS (`FilenamePatternExtractor.java`)** : exécute les regex utilisateur sur virtual thread avec un timeout strict de 5 secondes pour éviter tout gel serveur.
13. **Protection SSRF native Spring Boot 4 (`RestClientConfig.java`)** : exploite `HttpClientSettings.withInetAddressFilter()` bloquant 29 plages IPv4/IPv6 privées tout en permettant une dérogation explicite `OIDC_ALLOW_UNSAFE_HOSTS` uniquement pour le `RestTemplate` OIDC.
14. **OIDC Back-Channel Logout avec révocation WebSocket instantanée** (`BackchannelLogoutService` → `Topic.SESSION_REVOKED`) + **Testeur de diagnostic OIDC intégré** (`OidcDiagnosticService`).
15. **Tri aléatoire paginable sans doublons** (`BookSortRegistry.randomOrderExpression`) via `md5(id + ":" + seed)` côté SQL, et **Favicon SVG dynamique** qui adopte en direct la couleur d'accent du thème utilisateur + police d'accessibilité **Atkinson Hyperlegible**.
16. **Détection des déplacements sur disque (`PendingDeletionPool`)** : préserve l'identité, les étagères et la progression d'un livre déplacé ou renommé en dehors de Grimmory grâce au matching par `FileFingerprint`.
17. **Écarts notables code vs documentation découverts lors de l'audit** :
    - La doc `readers/pdf-reader.mdx` mentionne encore *PDF.js*, alors que le code utilise désormais **`@embedpdf/pdfium` (WASM PDFium)**.
    - La doc `customization/custom-icons.mdx` mentionne *Prime Icons*, alors que la migration `V144` et le code ont migré vers **Lucide Icons** + Custom SVGs.
    - L'ancien `docs/Komga-API.md` indique que l'extraction de pages individuelles n'est pas implémentée, alors que `KomgaService.getBookPageImage()` streame bien chaque page CBX et PDF (avec conversion PNG optionnelle).
    - `ttsPositionCfi` est déjà modélisé en DB (`V131`) et API pour la synchro TTS mobile, mais aucun contrôle TTS n'est encore branché dans l'UI web malgré la présence de `assets/foliate/tts.js`.
