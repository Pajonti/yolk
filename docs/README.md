# Yolk — Dossier de Spécification Fonctionnelle & Architecturale

> **Vision produit** : **Yolk** est une plateforme web auto-hébergée tout-en-un — livrable dans une **image Docker unique** (BFF **Spring Boot / Java 25** + Frontend **Vue.js 3** + base de données **SQLite embarquée**) — unifiant dans un seul produit cohérent les fonctionnalités de **Grimmory**, **Bindery**, **Audiobookshelf** et **Calibre-Web Automated**.

---

## Carte de Navigation du Rapport

| Document | Contenu | Usage principal |
|---|---|---|
| **[01 — Matrice Comparative Exhaustive](01-matrice-comparative.md)** | Mise en parallèle détaillée des 4 applications sur **18 domaines fonctionnels**, comparatif des **21 fournisseurs de métadonnées**, et recensement des **18 « pépites » découvertes dans le code source**. | Comprendre qui fait quoi, où sont les recoupements, les manques et les choix de référence. |
| **[02 — Spécification Fonctionnelle (`MOD-01` → `MOD-16`)](02-specifications-fonctionnelles.md)** | Cahier des charges exhaustif de Yolk organisé en **16 modules** avec exigences numérotées (`REQ-xx-yy`) et priorisées (`P0` / `P1` / `P2`). | Référentiel fonctionnel complet pour la conception détaillée et le découpage en tickets/stories. |
| **[03 — Architecture Technique & Modèle de Données](03-architecture-et-modele-de-donnees.md)** | Architecture conteneur unique, tuning JVM Java 25, ingénierie **SQLite Double-Pool WAL + FTS5**, ERD complet, catalogue des **67 tables unifiées**, contrat BFF Vue 3 et packaging Docker. | Référentiel d'architecture pour initialiser le dépôt, le schéma SQLite et les pipelines CI/Docker. |
| **[04 — Décisions d'Architecture (ADR) & Feuille de Route](04-decisions-architecture-et-arbitrages.md)** | **13 ADR validées** (image unique avec Calibre CLI, Apache-2.0/MIT clean-room, adaptateur REST `/abs`, Maven + Flyway + jOOQ + SQLite Double-Pool, `SAFE_COPY_ON_WRITE`, PDFium WASM isolé, architecture sans Spring Modulith) et **plan de fabrication en 6 phases** (Acquisition *arr en Phase 2). | Référentiel de décisions figé avant le lancement de la Phase 0. |

### Annexes — Audits Complets du Code Source & de la Documentation
Chaque audit a été produit par inspection directe du code source (contrôleurs, schémas, migrations, services, jobs, lecteurs, protocoles, Dockerfile) et de la documentation officielle :

1. **[Audit Grimmory](annexes/audit-grimmory.md)** — `grimmory-tools/grimmory` (branche `develop`, Java 25 / Spring Boot 4.2 / Hibernate 7 / Angular 22 / MariaDB) + `grimmory-docs` v3.6.0.
2. **[Audit Bindery](annexes/audit-bindery.md)** — `vavallee/bindery` (Go 1.26 / React 19 / SQLite double-pool WAL / 137 migrations) + `docs/`.
3. **[Audit Audiobookshelf](annexes/audit-audiobookshelf.md)** — `advplyr/audiobookshelf` v2.39.0 (Node 24 / Express / Socket.IO / Nuxt-Vue / SQLite / FFmpeg) + `audiobookshelf-docs`.
4. **[Audit Calibre-Web Automated](annexes/audit-calibre-web-automated.md)** — `crocodilestick/Calibre-Web-Automated` v4.0.8 (Python 3.13 / Flask / s6-overlay / Calibre 9 / 3 bases SQLite, avec distinction systématique **[Socle CW]** vs **[Ajout CWA]**) + `cwa-wiki`.

---

## Synthèse Exécutive : Comment les 4 Piliers s'Assemblent dans Yolk

```mermaid
flowchart LR
    B["Bindery : Veille, Indexeurs, Clients DL, Validation, Requêtes & SQLite Ops"] --> Y["YOLK — Image Docker Unique (Java 25 Spring BFF + Vue 3 + SQLite)"]
    G["Grimmory : Catalogue Multi-Formats, Magic Shelves 56 champs, Lecteurs Foliate/PDFium/CBX, Kobo/KOReader/Komga, Reading DNA"] --> Y
    A["Audiobookshelf : Streaming HLS FFmpeg, Outils M4B & Chapitres, Podcasts complets, Open RSS, Partages & Sync Temps Réel"] --> Y
    C["Calibre-Web Automated : Auto-Ingest, Conversions 33 formats, EPUB Fixer 2.0, Polissage, Doublons 6 stratégies, E-Ink & QR Login"] --> Y
```

### Synthèse des 6 Choix Techniques Fondateurs (Validés)
1. **Un seul conteneur, une seule base SQLite locale (`/config/yolk.db`)** : architecture **Double-Pool HikariCP** (1 writer `BEGIN IMMEDIATE` + 6 readers `query_only` en mode WAL), recherche plein texte native **SQLite FTS5** (`unicode61 remove_diacritics 2`), sauvegardes en ligne sans blocage **`VACUUM INTO`** et restauration atomique **`.restore-pending`**.
2. **Backend Java 25 / Spring Boot 4 BFF (Maven)** : **Virtual Threads**, **ShenandoahGC compact + `-XX:+UseCompactObjectHeaders`**, architecture claire par packages métier (**sans Spring Modulith**, cf. [ADR-13](04-decisions-architecture-et-arbitrages.md#adr-13)), accès SQL via **Maven + Flyway + jOOQ (OSS Apache-2.0)** (cf. [ADR-05](04-decisions-architecture-et-arbitrages.md#adr-05)), sécurité multi-chaînes (cookies `HttpOnly` + CSRF pour Vue 3, OIDC PKCE + Back-Channel Logout, Forward Auth fail-closed, Magic Link/QR Code liseuse, Argon2id anti-OOM, SSRF 4 niveaux, Audit Log ; sans Google Drive ni LDAP natif).
3. **Frontend Vue.js 3 SPA + Mode Léger E-Ink** : TypeScript, `pnpm`/Vite, Pinia, TanStack Query/Table/Virtual, Tailwind 4 + Reka UI (WCAG AA), lecteur audio persistant superposable au lecteur ebook (**Foliate.js** streaming EPUB + **`@embedpdf/pdfium` WASM** en iframe COOP/COEP isolée + **CBX Canvas** Webtoon/RTL/Loupe), plus vue HTML légère + login QR Code pour liseuses.
4. **Réconciliation Hardlinks *arr ↔ Écriture de Métadonnées** : protection automatique **`SAFE_COPY_ON_WRITE`** vérifiant `unix:nlink > 1` avant toute modification disque afin de ne jamais casser le seeding BitTorrent (cf. [ADR-03](04-decisions-architecture-et-arbitrages.md#adr-03)).
5. **Écosystème Liseuses & Mobile** : pont triple de position **EPUB CFI ↔ KoboSpanMap ↔ KOReader XPointer ↔ Hardcover** (+ historique `partialMD5` illimité), OPDS 1.2, Komga API, Open RSS Feeds, **et adaptateur REST compatible Audiobookshelf sous `/abs`** (pour Plappa, ShelfPlayer, Lissen, CarPlay/Android Auto — sans Socket.IO v4, cf. [ADR-02](04-decisions-architecture-et-arbitrages.md#adr-02)).
6. **Image Docker Unique Complète (~780 Mo, Debian/Ubuntu glibc)** : embarque systématiquement **Calibre CLI** (`ebook-convert`, `ebook-polish`, plugins `/config/calibre/plugins`, patch ELF Qt6 auto si noyau `< 6.0`), `ffmpeg`/`ffprobe`, `kepubify`, `pdfium4j`, `libarchive` et **EPUB Fixer 2.0** natif Java, sous licence **Apache-2.0 / MIT clean-room** avec outils GPL isolés en CLI (cf. [ADR-01](04-decisions-architecture-et-arbitrages.md#adr-01) & [ADR-11](04-decisions-architecture-et-arbitrages.md#adr-11)).
