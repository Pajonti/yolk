package eu.pajonti.yolk.protocols.kobo;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.bridge.EpubSpineAnalyzer;
import eu.pajonti.yolk.protocols.bridge.KepubConverterService;
import eu.pajonti.yolk.protocols.bridge.TriplePositionBridgeService;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import eu.pajonti.yolk.shelves.ShelfService;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * Full Kobo Sync server engine (REQ-12-02):
 * - 100% offline mode by default (proxy_enabled=0) with optional Kobo Store Proxy (SsrfGuard STRICT).
 * - Revocable per-user URL token (SHA-256 hash + AES-256-GCM encrypted copy for UI display).
 * - Incremental snapshot sync (/v1/library/sync) across Kobo-synced Shelves & Magic Shelves with 2-way delete propagation.
 * - On-the-fly EPUB/CBX -> KEPUB conversion via KepubConverterService + kobo_span_maps indexing.
 * - ReadingState <-> TriplePositionBridgeService, ratings, native Kobo Tags <-> Shelves, and /v3 annotations -> Notebook.
 */
@Service
public class KoboSyncService {

    private static final Logger log = LoggerFactory.getLogger(KoboSyncService.class);

    public record KoboSettingsView(
            String token,
            String apiEndpointPath,
            boolean proxyEnabled,
            boolean autoSyncAllShelves,
            boolean convertToKepub,
            boolean convertCbxToKepub,
            int cbxJpegQuality,
            double progressMinThreshold,
            double progressFinishedThreshold,
            boolean forceFullSync,
            String lastSyncAt,
            long syncedBookCount
    ) {}

    public record UpdateKoboSettingsInput(
            Boolean proxyEnabled,
            Boolean autoSyncAllShelves,
            Boolean convertToKepub,
            Boolean convertCbxToKepub,
            Integer cbxJpegQuality,
            Double progressMinThreshold,
            Double progressFinishedThreshold
    ) {}

    public enum KoboAuthError {
        NONE, INVALID, FORBIDDEN_REQUESTER, FORBIDDEN_PERMISSION
    }

    public record KoboAuthResult(
            YolkPrincipal principal,
            KoboUserSettingsRecord settings,
            KoboAuthError error
    ) {}

    public record KoboSyncOutput(
            List<Map<String, Object>> entitlements,
            String syncToken,
            String snapshotId
    ) {}

    public record KoboDownloadFile(
            Path path,
            String fileName,
            String mediaType,
            boolean kepubConverted
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final UserService userService;
    private final SecretCryptoService crypto;
    private final SettingsRegistry settingsRegistry;
    private final CatalogSecurityScope securityScope;
    private final ReaderFileResolver fileResolver;
    private final KepubConverterService kepubConverter;
    private final EpubSpineAnalyzer spineAnalyzer;
    private final TriplePositionBridgeService positionBridge;
    private final ShelfService shelfService;
    private final MagicShelfService magicShelfService;
    private final SsrfGuard ssrfGuard;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public KoboSyncService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            UserService userService,
            SecretCryptoService crypto,
            SettingsRegistry settingsRegistry,
            CatalogSecurityScope securityScope,
            ReaderFileResolver fileResolver,
            KepubConverterService kepubConverter,
            EpubSpineAnalyzer spineAnalyzer,
            TriplePositionBridgeService positionBridge,
            ShelfService shelfService,
            MagicShelfService magicShelfService,
            SsrfGuard ssrfGuard,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.userService = userService;
        this.crypto = crypto;
        this.settingsRegistry = settingsRegistry;
        this.securityScope = securityScope;
        this.fileResolver = fileResolver;
        this.kepubConverter = kepubConverter;
        this.spineAnalyzer = spineAnalyzer;
        this.positionBridge = positionBridge;
        this.shelfService = shelfService;
        this.magicShelfService = magicShelfService;
        this.ssrfGuard = ssrfGuard;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    // -------------------------------------------------------------------------
    // User Settings & Revocable Token Management (/api/v1/kobo/**)
    // -------------------------------------------------------------------------

    @Transactional
    public KoboSettingsView getOrCreateSettings(YolkPrincipal principal) {
        assertKoboAllowed(principal);
        KoboUserSettingsRecord rec = writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (rec == null) {
            rec = createDefaultSettings(principal.userId());
        }
        return toView(writeDsl, rec);
    }

    @Transactional
    public KoboSettingsView updateSettings(YolkPrincipal principal, UpdateKoboSettingsInput in) {
        assertKoboAllowed(principal);
        KoboUserSettingsRecord rec = writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (rec == null) {
            rec = createDefaultSettings(principal.userId());
        }
        var upd = writeDsl.update(KoboUserSettings.KOBO_USER_SETTINGS)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, Instant.now().toString());
        if (in.proxyEnabled() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.PROXY_ENABLED, in.proxyEnabled() ? 1 : 0);
        if (in.autoSyncAllShelves() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.AUTO_SYNC_ALL_SHELVES, in.autoSyncAllShelves() ? 1 : 0);
        if (in.convertToKepub() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.CONVERT_TO_KEPUB, in.convertToKepub() ? 1 : 0);
        if (in.convertCbxToKepub() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.CONVERT_CBX_TO_KEPUB, in.convertCbxToKepub() ? 1 : 0);
        if (in.cbxJpegQuality() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.CBX_JPEG_QUALITY, Math.clamp(in.cbxJpegQuality(), 40, 100));
        if (in.progressMinThreshold() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.PROGRESS_MIN_THRESHOLD, Math.clamp(in.progressMinThreshold(), 0.0, 50.0));
        if (in.progressFinishedThreshold() != null) upd = upd.set(KoboUserSettings.KOBO_USER_SETTINGS.PROGRESS_FINISHED_THRESHOLD, Math.clamp(in.progressFinishedThreshold(), 50.0, 100.0));
        upd.where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId())).execute();

        KoboUserSettingsRecord refreshed = writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .fetchOne();
        return toView(writeDsl, refreshed);
    }

    @Transactional
    public KoboSettingsView rotateToken(YolkPrincipal principal) {
        assertKoboAllowed(principal);
        String rawToken = crypto.randomToken(24);
        String hash = crypto.sha256Hex(rawToken);
        String enc = crypto.encrypt(rawToken);
        String now = Instant.now().toString();

        KoboUserSettingsRecord existing = writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (existing == null) {
            writeDsl.insertInto(KoboUserSettings.KOBO_USER_SETTINGS)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID, principal.userId())
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_HASH, hash)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_ENC, enc)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.PROXY_ENABLED, 0)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.CREATED_AT, now)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, now)
                    .execute();
        } else {
            writeDsl.update(KoboUserSettings.KOBO_USER_SETTINGS)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_HASH, hash)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_ENC, enc)
                    .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, now)
                    .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                    .execute();
        }
        auditService.record(AuditAction.KOBO_TOKEN_ROTATED, "SUCCESS", principal, "kobo_user_settings", principal.userId(), null, null, Map.of("action", "rotate"));
        return toView(writeDsl, writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne());
    }

    @Transactional
    public void revokeToken(YolkPrincipal principal) {
        assertKoboAllowed(principal);
        writeDsl.deleteFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .execute();
        auditService.record(AuditAction.KOBO_TOKEN_ROTATED, "SUCCESS", principal, "kobo_user_settings", principal.userId(), null, null, Map.of("action", "revoke"));
    }

    @Transactional
    public KoboSettingsView forceFullSync(YolkPrincipal principal) {
        assertKoboAllowed(principal);
        KoboUserSettingsRecord rec = writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (rec == null) rec = createDefaultSettings(principal.userId());
        writeDsl.update(KoboUserSettings.KOBO_USER_SETTINGS)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.FORCE_FULL_SYNC, 1)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, Instant.now().toString())
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .execute();
        return toView(writeDsl, writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne());
    }

    public KoboAuthResult authenticateToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return new KoboAuthResult(null, null, KoboAuthError.INVALID);
        }
        String hash = crypto.sha256Hex(rawToken.trim());
        KoboUserSettingsRecord settings = readDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_HASH.eq(hash))
                .fetchOne();
        if (settings == null) {
            return new KoboAuthResult(null, null, KoboAuthError.INVALID);
        }
        Optional<UsersRecord> userOpt = userService.findRecordById(settings.getUserId());
        if (userOpt.isEmpty()) {
            return new KoboAuthResult(null, null, KoboAuthError.INVALID);
        }
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getIsLocked() == 1) {
            return new KoboAuthResult(null, null, KoboAuthError.INVALID);
        }
        YolkPrincipal principal = userService.toPrincipal(user, "kobo:" + user.getId(), YolkPrincipal.AuthSource.API_KEY);
        if (principal.isRequesterOnly()) {
            return new KoboAuthResult(null, null, KoboAuthError.FORBIDDEN_REQUESTER);
        }
        if (!principal.has(Permission.CAN_SYNC_KOBO)) {
            return new KoboAuthResult(null, null, KoboAuthError.FORBIDDEN_PERMISSION);
        }
        return new KoboAuthResult(principal, settings, KoboAuthError.NONE);
    }

    // -------------------------------------------------------------------------
    // Kobo Protocol Endpoints (/api/kobo/{token}/v1/...)
    // -------------------------------------------------------------------------

    public Map<String, Object> buildInitializationResponse(String baseApiUrl) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("image_host", baseApiUrl);
        resources.put("image_url_template", baseApiUrl + "/v1/covers/{ImageId}/{width}/{height}/false/image.jpg");
        resources.put("image_url_quality_template", baseApiUrl + "/v1/covers/{ImageId}/{width}/{height}/{Quality}/{IsGreyscale}/image.jpg");
        resources.put("library_sync", baseApiUrl + "/v1/library/sync");
        resources.put("library_search", baseApiUrl + "/v1/library/search");
        resources.put("library_items", baseApiUrl + "/v1/user/library");
        resources.put("reading_state", baseApiUrl + "/v1/library/{Ids}/state");
        resources.put("user_profile", baseApiUrl + "/v1/user/profile");
        resources.put("user_wishlist", baseApiUrl + "/v1/user/wishlist");
        resources.put("user_recommendations", baseApiUrl + "/v1/user/recommendations");
        resources.put("tags", baseApiUrl + "/v1/library/tags");
        resources.put("annotations", baseApiUrl + "/v3/content/{Id}/annotations");
        resources.put("sign_in_page", baseApiUrl + "/v1/auth/device");
        resources.put("oauth_host", baseApiUrl + "/v1/auth");
        return Map.of("Resources", resources);
    }

    @Transactional
    public KoboSyncOutput performIncrementalSync(
            YolkPrincipal principal,
            KoboUserSettingsRecord settings,
            String incomingSyncToken,
            String baseApiUrl
    ) {
        String now = Instant.now().toString();
        boolean fullSync = settings.getForceFullSync() == 1 || incomingSyncToken == null || incomingSyncToken.isBlank();

        // 1. Gather all eligible works from Kobo-synced Shelves & Magic Shelves
        LinkedHashMap<String, List<String>> tagToWorkIds = new LinkedHashMap<>();
        Map<String, String> tagIdToName = new LinkedHashMap<>();
        LinkedHashSet<String> eligibleWorkIds = new LinkedHashSet<>();

        List<ShelvesRecord> shelves = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId())
                        .or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .and(settings.getAutoSyncAllShelves() == 1
                        ? Shelves.SHELVES.USER_ID.eq(principal.userId())
                        : Shelves.SHELVES.KOBO_SYNC.eq(1))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .fetch();

        for (ShelvesRecord shelf : shelves) {
            List<String> ids = readDsl.select(Works.WORKS.ID)
                    .from(Works.WORKS)
                    .join(ShelfItems.SHELF_ITEMS).on(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID))
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelf.getId())
                            .and(securityScope.visibleWorksCondition(principal)))
                    .orderBy(ShelfItems.SHELF_ITEMS.SORT_ORDER.asc(), ShelfItems.SHELF_ITEMS.ADDED_AT.desc())
                    .fetchInto(String.class);
            tagIdToName.put("shelf:" + shelf.getId(), shelf.getName());
            tagToWorkIds.put("shelf:" + shelf.getId(), ids);
            eligibleWorkIds.addAll(ids);
        }

        List<MagicShelvesRecord> magicShelves = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.KOBO_SYNC.eq(1))
                .and(MagicShelves.MAGIC_SHELVES.USER_ID.eq(principal.userId())
                        .or(MagicShelves.MAGIC_SHELVES.IS_PUBLIC.eq(1))
                        .or(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1)))
                .orderBy(MagicShelves.MAGIC_SHELVES.NAME.asc())
                .fetch();

        for (MagicShelvesRecord ms : magicShelves) {
            List<String> ids = magicShelfService.evaluateWorkIds(principal, ms.getId());
            tagIdToName.put("magic:" + ms.getId(), ms.getName());
            tagToWorkIds.put("magic:" + ms.getId(), ids);
            eligibleWorkIds.addAll(ids);
        }

        // Keep only works that have an actual readable ebook/comic media_file
        Map<String, WorksRecord> eligibleWorks = new LinkedHashMap<>();
        Map<String, MediaFilesRecord> primaryFiles = new LinkedHashMap<>();
        if (!eligibleWorkIds.isEmpty()) {
            List<WorksRecord> rows = readDsl.selectFrom(Works.WORKS)
                    .where(Works.WORKS.ID.in(eligibleWorkIds).and(securityScope.visibleWorksCondition(principal)))
                    .fetch();
            for (WorksRecord w : rows) {
                MediaFilesRecord mf = positionBridge.findPrimaryReadableFile(w.getId());
                if (mf != null) {
                    eligibleWorks.put(w.getId(), w);
                    primaryFiles.put(w.getId(), mf);
                }
            }
        }

        // 2. Load previous synced state
        Map<String, KoboSyncedBooksRecord> previouslySynced = readDsl.selectFrom(KoboSyncedBooks.KOBO_SYNCED_BOOKS)
                .where(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID.eq(principal.userId()))
                .fetchMap(KoboSyncedBooks.KOBO_SYNCED_BOOKS.WORK_ID);

        // 3. Create new snapshot row
        String snapshotId = UUID.randomUUID().toString();
        writeDsl.insertInto(KoboSnapshots.KOBO_SNAPSHOTS)
                .set(KoboSnapshots.KOBO_SNAPSHOTS.ID, snapshotId)
                .set(KoboSnapshots.KOBO_SNAPSHOTS.USER_ID, principal.userId())
                .set(KoboSnapshots.KOBO_SNAPSHOTS.CREATED_AT, now)
                .execute();

        List<Map<String, Object>> payload = new ArrayList<>();

        // 4. Emit NewEntitlement / ChangedEntitlement for eligible works
        for (Map.Entry<String, WorksRecord> entry : eligibleWorks.entrySet()) {
            String workId = entry.getKey();
            WorksRecord work = entry.getValue();
            MediaFilesRecord mf = primaryFiles.get(workId);
            KoboSyncedBooksRecord prev = previouslySynced.get(workId);

            boolean isNew = prev == null || prev.getIsRemoved() == 1 || fullSync;
            boolean isChanged = !isNew && (work.getUpdatedAt() != null && prev.getLastSyncedAt() != null
                    && work.getUpdatedAt().compareTo(prev.getLastSyncedAt()) > 0);

            if (isNew || isChanged) {
                Map<String, Object> entitlementBlock = buildEntitlementPayload(principal, settings, work, mf, baseApiUrl, false, now);
                payload.add(Map.of(isNew ? "NewEntitlement" : "ChangedEntitlement", entitlementBlock));
            }

            writeDsl.insertInto(KoboSyncedBooks.KOBO_SYNCED_BOOKS)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID, principal.userId())
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.WORK_ID, workId)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.ENTITLEMENT_ID, workId)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.SNAPSHOT_ID, snapshotId)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.IS_REMOVED, 0)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.LAST_SYNCED_AT, now)
                    .onConflict(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID, KoboSyncedBooks.KOBO_SYNCED_BOOKS.WORK_ID)
                    .doUpdate()
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.SNAPSHOT_ID, snapshotId)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.IS_REMOVED, 0)
                    .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.LAST_SYNCED_AT, now)
                    .execute();
        }

        // 5. Emit 2-way delete (IsRemoved = true) for books removed from Kobo shelves/Magic Shelves
        for (Map.Entry<String, KoboSyncedBooksRecord> entry : previouslySynced.entrySet()) {
            String workId = entry.getKey();
            KoboSyncedBooksRecord prev = entry.getValue();
            if (prev.getIsRemoved() == 0 && !eligibleWorks.containsKey(workId)) {
                Map<String, Object> bookEntitlement = new LinkedHashMap<>();
                bookEntitlement.put("Id", workId);
                bookEntitlement.put("RevisionId", workId);
                bookEntitlement.put("CrossRevisionId", workId);
                bookEntitlement.put("IsRemoved", true);
                bookEntitlement.put("Status", "Deleted");
                bookEntitlement.put("LastModified", now);
                payload.add(Map.of("ChangedEntitlement", Map.of("BookEntitlement", bookEntitlement)));

                writeDsl.update(KoboSyncedBooks.KOBO_SYNCED_BOOKS)
                        .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.IS_REMOVED, 1)
                        .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.SNAPSHOT_ID, snapshotId)
                        .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.LAST_SYNCED_AT, now)
                        .where(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID.eq(principal.userId()))
                        .and(KoboSyncedBooks.KOBO_SYNCED_BOOKS.WORK_ID.eq(workId))
                        .execute();
            }
        }

        // 6. Emit Kobo native Collections / Tags for Shelves & Magic Shelves
        for (Map.Entry<String, List<String>> tagEntry : tagToWorkIds.entrySet()) {
            String tagId = tagEntry.getKey();
            List<Map<String, Object>> items = tagEntry.getValue().stream()
                    .filter(eligibleWorks::containsKey)
                    .map(wid -> Map.<String, Object>of("RevisionId", wid, "Type", "ProductRevisionTagItem"))
                    .toList();
            Map<String, Object> tagObj = new LinkedHashMap<>();
            tagObj.put("Id", tagId);
            tagObj.put("Name", tagIdToName.getOrDefault(tagId, "Yolk Shelf"));
            tagObj.put("Type", "UserTag");
            tagObj.put("LastModified", now);
            tagObj.put("Items", items);
            payload.add(Map.of("NewTag", Map.of("Tag", tagObj)));
        }

        // 7. Mark settings synced
        writeDsl.update(KoboUserSettings.KOBO_USER_SETTINGS)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.LAST_SYNC_AT, now)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.FORCE_FULL_SYNC, 0)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, now)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(principal.userId()))
                .execute();

        String syncToken = encodeSyncToken(snapshotId, now, eligibleWorks.size());
        return new KoboSyncOutput(payload, syncToken, snapshotId);
    }

    public KoboDownloadFile resolveDownloadFile(YolkPrincipal principal, KoboUserSettingsRecord settings, String workId) throws IOException {
        fileResolver.assertWorkVisible(principal, workId);
        MediaFilesRecord mf = positionBridge.findPrimaryReadableFile(workId);
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No readable ebook attached to work");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        String type = mf.getFileType() == null ? "EPUB" : mf.getFileType().toUpperCase(Locale.ROOT);
        boolean isComic = Set.of("CBZ", "CBR", "CB7", "CBT").contains(type);
        boolean isEpub = "EPUB".equals(type) || "KEPUB".equals(type);

        boolean shouldConvert = (isEpub && settings.getConvertToKepub() == 1)
                || (isComic && settings.getConvertCbxToKepub() == 1);

        if (shouldConvert) {
            var conv = kepubConverter.convertOrGetCached(mf, resolved.diskPath(), resolved.work().getTitle(), settings.getCbxJpegQuality());
            String safeName = sanitizeFilename(resolved.work().getTitle()) + ".kepub.epub";
            return new KoboDownloadFile(conv.kepubPath(), safeName, "application/epub+zip", true);
        }

        String safeName = sanitizeFilename(resolved.work().getTitle()) + "." + type.toLowerCase(Locale.ROOT);
        return new KoboDownloadFile(resolved.diskPath(), safeName, "application/epub+zip", false);
    }

    public List<Map<String, Object>> getReadingState(YolkPrincipal principal, String workId) {
        fileResolver.assertWorkVisible(principal, workId);
        MediaFilesRecord mf = positionBridge.findPrimaryReadableFile(workId);
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No readable ebook attached to work");
        }
        return List.of(buildReadingStateObject(principal, workId, mf));
    }

    @Transactional
    public Map<String, Object> updateReadingState(
            YolkPrincipal principal,
            KoboUserSettingsRecord settings,
            String workId,
            Map<String, Object> body
    ) {
        fileResolver.assertWorkVisible(principal, workId);
        List<Map<String, Object>> states = extractListOfMaps(body != null ? body.get("ReadingStates") : null);
        if (states.isEmpty() && body != null && (body.containsKey("CurrentBookmark") || body.containsKey("StatusInfo"))) {
            states = List.of(body);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> st : states) {
            String targetWorkId = asString(st.get("EntitlementId"));
            if (targetWorkId == null || targetWorkId.isBlank()) targetWorkId = workId;

            Map<String, Object> bookmark = asMap(st.get("CurrentBookmark"));
            Map<String, Object> location = asMap(bookmark.get("Location"));
            Map<String, Object> statusInfo = asMap(st.get("StatusInfo"));

            String href = asString(location.get("Source"));
            String spanId = asString(location.get("Value"));
            Double contentPct = asDouble(bookmark.get("ContentSourceProgressPercent"));
            Double overallPct = asDouble(bookmark.get("ProgressPercent"));
            String koboStatus = asString(statusInfo.get("Status"));

            positionBridge.syncFromKobo(
                    principal, targetWorkId, href, spanId, contentPct, overallPct, koboStatus,
                    settings.getProgressMinThreshold(), settings.getProgressFinishedThreshold()
            );

            results.add(Map.of(
                    "EntitlementId", targetWorkId,
                    "CurrentBookmarkResult", Map.of("Result", "Success"),
                    "StatisticsResult", Map.of("Result", "Success"),
                    "StatusInfoResult", Map.of("Result", "Success")
            ));
        }

        return Map.of(
                "RequestResult", "Success",
                "UpdateResults", results
        );
    }

    @Transactional
    public Map<String, Object> submitRating(YolkPrincipal principal, String workId, int rating) {
        fileResolver.assertWorkVisible(principal, workId);
        int clamped = Math.clamp(rating, 1, 5);
        String now = Instant.now().toString();
        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNREAD")
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, 0.0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, (double) clamped)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .doUpdate()
                .set(UserWorkProgress.USER_WORK_PROGRESS.PERSONAL_RATING, (double) clamped)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
        return Map.of("EntitlementId", workId, "Rating", clamped, "Result", "Success");
    }

    /**
     * 2-way delete from Kobo e-reader: removes work from user's Kobo-synced standard shelves and archives it.
     */
    @Transactional
    public void deleteEntitlementFromDevice(YolkPrincipal principal, String workId) {
        String now = Instant.now().toString();
        List<String> koboShelfIds = writeDsl.select(Shelves.SHELVES.ID)
                .from(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()))
                .and(Shelves.SHELVES.KOBO_SYNC.eq(1))
                .fetchInto(String.class);

        for (String shelfId : koboShelfIds) {
            int removed = writeDsl.deleteFrom(ShelfItems.SHELF_ITEMS)
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId))
                    .and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(workId))
                    .execute();
            if (removed > 0) {
                writeDsl.insertInto(ShelfArchives.SHELF_ARCHIVES)
                        .set(ShelfArchives.SHELF_ARCHIVES.ID, UUID.randomUUID().toString())
                        .set(ShelfArchives.SHELF_ARCHIVES.USER_ID, principal.userId())
                        .set(ShelfArchives.SHELF_ARCHIVES.SHELF_ID, shelfId)
                        .set(ShelfArchives.SHELF_ARCHIVES.WORK_ID, workId)
                        .set(ShelfArchives.SHELF_ARCHIVES.ARCHIVED_AT, now)
                        .execute();
            }
        }
        writeDsl.update(KoboSyncedBooks.KOBO_SYNCED_BOOKS)
                .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.IS_REMOVED, 1)
                .set(KoboSyncedBooks.KOBO_SYNCED_BOOKS.LAST_SYNCED_AT, now)
                .where(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID.eq(principal.userId()))
                .and(KoboSyncedBooks.KOBO_SYNCED_BOOKS.WORK_ID.eq(workId))
                .execute();
    }

    // -------------------------------------------------------------------------
    // Kobo Tags <-> Yolk Shelves
    // -------------------------------------------------------------------------

    public List<Map<String, Object>> listTags(YolkPrincipal principal) {
        List<ShelvesRecord> shelves = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()))
                .and(Shelves.SHELVES.KOBO_SYNC.eq(1))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .fetch();
        List<Map<String, Object>> out = new ArrayList<>();
        for (ShelvesRecord s : shelves) {
            List<String> workIds = readDsl.select(ShelfItems.SHELF_ITEMS.WORK_ID)
                    .from(ShelfItems.SHELF_ITEMS)
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(s.getId()))
                    .fetchInto(String.class);
            List<Map<String, Object>> items = workIds.stream()
                    .map(wid -> Map.<String, Object>of("RevisionId", wid, "Type", "ProductRevisionTagItem"))
                    .toList();
            out.add(Map.of(
                    "Id", s.getId(),
                    "Name", s.getName(),
                    "Type", "UserTag",
                    "LastModified", s.getUpdatedAt(),
                    "Items", items
            ));
        }
        return out;
    }

    @Transactional
    public Map<String, Object> createTag(YolkPrincipal principal, String name, List<String> workIds) {
        String safeName = (name == null || name.isBlank()) ? "Kobo Shelf" : name.trim();
        var shelf = shelfService.create(principal, new ShelfService.UpsertShelfInput(
                safeName, "Synced from Kobo", "bookmark", false, true, true
        ));
        if (workIds != null) {
            for (String wid : workIds) {
                shelfService.addWork(principal, shelf.id(), wid);
            }
        }
        return Map.of("Id", shelf.id(), "Name", shelf.name(), "Type", "UserTag");
    }

    @Transactional
    public void addItemsToTag(YolkPrincipal principal, String tagId, List<String> workIds) {
        String shelfId = stripTagPrefix(tagId);
        if (workIds == null) return;
        for (String wid : workIds) {
            shelfService.addWork(principal, shelfId, wid);
        }
    }

    @Transactional
    public void removeItemsFromTag(YolkPrincipal principal, String tagId, List<String> workIds) {
        String shelfId = stripTagPrefix(tagId);
        if (workIds == null) return;
        for (String wid : workIds) {
            shelfService.removeWork(principal, shelfId, wid);
        }
    }

    // -------------------------------------------------------------------------
    // Kobo v3 Annotations -> Unified Notebook
    // -------------------------------------------------------------------------

    @Transactional
    public Map<String, Object> syncAnnotations(YolkPrincipal principal, String workId, Map<String, Object> payload) {
        fileResolver.assertWorkVisible(principal, workId);
        MediaFilesRecord mf = positionBridge.findPrimaryReadableFile(workId);
        EpubSpineAnalyzer.BookSpanMap spanMap = null;
        if (mf != null) {
            try {
                var resolved = fileResolver.resolveForRead(principal, mf.getId());
                spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), resolved.diskPath());
            } catch (Exception ignored) {}
        }

        String now = Instant.now().toString();
        int upserted = 0;
        int deleted = 0;

        List<Map<String, Object>> updates = new ArrayList<>();
        updates.addAll(extractListOfMaps(payload != null ? payload.get("updatedAnnotations") : null));
        updates.addAll(extractListOfMaps(payload != null ? payload.get("annotations") : null));

        for (Map<String, Object> ann : updates) {
            String koboAnnId = asString(ann.get("id"));
            if (koboAnnId == null || koboAnnId.isBlank()) koboAnnId = asString(ann.get("Id"));
            if (koboAnnId == null || koboAnnId.isBlank()) koboAnnId = UUID.randomUUID().toString();

            String highlightedText = firstNonBlank(asString(ann.get("highlightedText")), asString(ann.get("text")), asString(ann.get("selectedText")));
            String noteText = firstNonBlank(asString(ann.get("noteText")), asString(ann.get("note")), asString(ann.get("annotation")));
            String color = firstNonBlank(asString(ann.get("color")), "yellow");
            String chapterTitle = asString(ann.get("chapterTitle"));
            Map<String, Object> location = asMap(ann.get("location"));
            String spanRef = firstNonBlank(asString(location.get("span")), asString(ann.get("span")), asString(ann.get("cfi")));
            String href = asString(location.get("source"));

            String anchorValue = spanRef != null ? spanRef : "kobo.1.1";
            if (spanMap != null && spanRef != null && spanRef.startsWith("kobo.")) {
                var loc = spineAnalyzer.fromKoboLocation(spanMap, href, spanRef, null, null);
                anchorValue = loc.cfi();
            }

            String entryType = (noteText != null && !noteText.isBlank() && (highlightedText == null || highlightedText.isBlank()))
                    ? "NOTE" : "HIGHLIGHT";

            NotebookEntriesRecord existing = writeDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                    .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId()))
                    .and(NotebookEntries.NOTEBOOK_ENTRIES.KOBO_ANNOTATION_ID.eq(koboAnnId))
                    .fetchOne();

            if (existing != null) {
                writeDsl.update(NotebookEntries.NOTEBOOK_ENTRIES)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, highlightedText)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, noteText)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, anchorValue)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.COLOR, color)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE, chapterTitle)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.VERSION, existing.getVersion() + 1)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                        .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(existing.getId()))
                        .execute();
            } else {
                writeDsl.insertInto(NotebookEntries.NOTEBOOK_ENTRIES)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.ID, UUID.randomUUID().toString())
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID, principal.userId())
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID, workId)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.MEDIA_FILE_ID, mf != null ? mf.getId() : null)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.ENTRY_TYPE, entryType)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_TYPE, "CFI")
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.ANCHOR_VALUE, anchorValue)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.SELECTED_TEXT, highlightedText)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.NOTE_CONTENT, noteText)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.STYLE, "highlight")
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.COLOR, color)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.CHAPTER_TITLE, chapterTitle)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.PRIORITY, 0)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.VERSION, 1)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.KOBO_ANNOTATION_ID, koboAnnId)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.CREATED_AT, now)
                        .set(NotebookEntries.NOTEBOOK_ENTRIES.UPDATED_AT, now)
                        .execute();
            }
            upserted++;
        }

        Object delObj = payload != null ? payload.get("deletedAnnotationIds") : null;
        if (delObj instanceof List<?> delList) {
            for (Object idObj : delList) {
                if (idObj != null) {
                    deleted += writeDsl.deleteFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                            .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId()))
                            .and(NotebookEntries.NOTEBOOK_ENTRIES.KOBO_ANNOTATION_ID.eq(idObj.toString()))
                            .execute();
                }
            }
        }

        return Map.of("result", "Success", "upserted", upserted, "deleted", deleted);
    }

    // -------------------------------------------------------------------------
    // Optional Kobo Store Proxy (ONLY when proxy_enabled = 1)
    // -------------------------------------------------------------------------

    public Optional<ResponseEntity<byte[]>> proxyToKoboStore(
            KoboUserSettingsRecord settings,
            String subPath,
            String query,
            HttpMethod method,
            byte[] body
    ) {
        if (settings == null || settings.getProxyEnabled() != 1) {
            return Optional.empty();
        }
        String upstreamBase = settingsRegistry.getString("kobo.store_proxy_url");
        if (upstreamBase == null || upstreamBase.isBlank()) {
            upstreamBase = "https://storeapi.kobo.com";
        }
        String cleanBase = upstreamBase.endsWith("/") ? upstreamBase.substring(0, upstreamBase.length() - 1) : upstreamBase;
        String cleanPath = subPath.startsWith("/") ? subPath : "/" + subPath;
        String fullUrl = cleanBase + cleanPath + (query != null && !query.isBlank() ? "?" + query : "");
        URI uri = URI.create(fullUrl);
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.STRICT);

        try {
            var spec = restClient.method(method).uri(uri);
            if (body != null && body.length > 0 && (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH)) {
                spec = spec.body(body);
            }
            ResponseEntity<byte[]> resp = spec.retrieve().toEntity(byte[].class);
            return Optional.of(resp);
        } catch (Exception e) {
            log.warn("Kobo Store Proxy request to {} failed: {}", uri, e.getMessage());
            return Optional.empty();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private Map<String, Object> buildEntitlementPayload(
            YolkPrincipal principal,
            KoboUserSettingsRecord settings,
            WorksRecord work,
            MediaFilesRecord mf,
            String baseApiUrl,
            boolean removed,
            String now
    ) {
        String workId = work.getId();
        List<String> authors = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetchInto(String.class);

        var seriesRow = readDsl.select(Series.SERIES.ID, Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_NUM, WorkSeries.WORK_SERIES.POSITION_STR)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(workId))
                .limit(1)
                .fetchOne();

        String coverId = workId + (work.getBookCoverHash() != null ? "?mtime=" + work.getBookCoverHash() : "");
        String format = (settings.getConvertToKepub() == 1) ? "KEPUB" : "EPUB3";

        Map<String, Object> bookEntitlement = new LinkedHashMap<>();
        bookEntitlement.put("Accessibility", "Full");
        bookEntitlement.put("ActivePeriod", Map.of("From", work.getAddedAt() != null ? work.getAddedAt() : now));
        bookEntitlement.put("Created", work.getAddedAt() != null ? work.getAddedAt() : now);
        bookEntitlement.put("CrossRevisionId", workId);
        bookEntitlement.put("Id", workId);
        bookEntitlement.put("IsHiddenFromArchive", false);
        bookEntitlement.put("IsLocked", false);
        bookEntitlement.put("IsRemoved", removed);
        bookEntitlement.put("LastModified", work.getUpdatedAt() != null ? work.getUpdatedAt() : now);
        bookEntitlement.put("OriginCategory", "Imported");
        bookEntitlement.put("RevisionId", workId);
        bookEntitlement.put("Status", removed ? "Deleted" : "Active");

        Map<String, Object> bookMeta = new LinkedHashMap<>();
        bookMeta.put("Categories", List.of("00000000-0000-0000-0000-000000000001"));
        bookMeta.put("Contributors", authors);
        bookMeta.put("ContributorRoles", authors.stream().map(a -> Map.of("Name", a)).toList());
        bookMeta.put("CoverImageId", coverId);
        bookMeta.put("CrossRevisionId", workId);
        bookMeta.put("Description", work.getDescription() != null ? work.getDescription() : "");
        bookMeta.put("DownloadUrls", List.of(Map.of(
                "DrmType", "None",
                "Format", format,
                "Platform", "Generic",
                "Size", mf.getSizeBytes(),
                "Url", baseApiUrl + "/v1/library/" + workId + "/download"
        )));
        bookMeta.put("EntitlementId", workId);
        bookMeta.put("Language", work.getLanguage() != null ? work.getLanguage() : "en");
        bookMeta.put("PublicationDate", work.getPublishedDate() != null ? work.getPublishedDate() : now);
        bookMeta.put("Publisher", Map.of("Name", work.getPublisher() != null ? work.getPublisher() : "Yolk", "Imprint", ""));
        bookMeta.put("RevisionId", workId);
        bookMeta.put("Title", work.getTitle());
        bookMeta.put("WorkId", workId);
        if (seriesRow != null) {
            Map<String, Object> sMap = new LinkedHashMap<>();
            sMap.put("Id", seriesRow.get(Series.SERIES.ID));
            sMap.put("Name", seriesRow.get(Series.SERIES.TITLE));
            Double num = seriesRow.get(WorkSeries.WORK_SERIES.POSITION_NUM);
            String posStr = seriesRow.get(WorkSeries.WORK_SERIES.POSITION_STR);
            if (num != null) {
                sMap.put("Number", posStr != null && !posStr.isBlank() ? posStr : (num == Math.floor(num) ? String.valueOf(num.intValue()) : String.valueOf(num)));
                sMap.put("NumberFloat", num);
            }
            bookMeta.put("Series", sMap);
        }

        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("BookEntitlement", bookEntitlement);
        wrapper.put("BookMetadata", bookMeta);
        wrapper.put("ReadingState", buildReadingStateObject(principal, workId, mf));
        return wrapper;
    }

    private Map<String, Object> buildReadingStateObject(YolkPrincipal principal, String workId, MediaFilesRecord mf) {
        var posOpt = positionBridge.readNormalizedForFile(principal, mf);
        String now = Instant.now().toString();
        double pct = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::progressPercent).orElse(0.0);
        double contentPct = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::contentSourceProgressPercent).orElse(0.0);
        String href = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::koboHref).orElse("chapter1.xhtml");
        String span = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::koboSpanId).orElse("kobo.1.1");
        String status = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::readStatus).orElse("UNREAD");
        String updated = posOpt.map(TriplePositionBridgeService.NormalizedReadingPosition::updatedAt).orElse(now);

        String koboStatus = switch (status) {
            case "READ" -> "Finished";
            case "READING" -> "Reading";
            default -> "ReadyToRead";
        };

        Map<String, Object> bookmark = new LinkedHashMap<>();
        bookmark.put("LastModified", updated);
        bookmark.put("ProgressPercent", Math.round(pct * 100.0) / 100.0);
        bookmark.put("ContentSourceProgressPercent", Math.round(contentPct * 100.0) / 100.0);
        bookmark.put("Location", Map.of(
                "Source", href,
                "Type", "KoboSpan",
                "Value", span
        ));

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("EntitlementId", workId);
        state.put("Created", updated);
        state.put("LastModified", updated);
        state.put("PriorityTimestamp", updated);
        state.put("CurrentBookmark", bookmark);
        state.put("Statistics", Map.of("LastModified", updated));
        state.put("StatusInfo", Map.of("LastModified", updated, "Status", koboStatus, "TimesStartedReading", pct > 0 ? 1 : 0));
        return state;
    }

    private KoboUserSettingsRecord createDefaultSettings(String userId) {
        String rawToken = crypto.randomToken(24);
        String now = Instant.now().toString();
        writeDsl.insertInto(KoboUserSettings.KOBO_USER_SETTINGS)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID, userId)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_HASH, crypto.sha256Hex(rawToken))
                .set(KoboUserSettings.KOBO_USER_SETTINGS.TOKEN_ENC, crypto.encrypt(rawToken))
                .set(KoboUserSettings.KOBO_USER_SETTINGS.PROXY_ENABLED, 0)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.AUTO_SYNC_ALL_SHELVES, 0)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.CONVERT_TO_KEPUB, 1)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.CONVERT_CBX_TO_KEPUB, 1)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.CBX_JPEG_QUALITY, 85)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.PROGRESS_MIN_THRESHOLD, 1.0)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.PROGRESS_FINISHED_THRESHOLD, 98.5)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.FORCE_FULL_SYNC, 0)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.CREATED_AT, now)
                .set(KoboUserSettings.KOBO_USER_SETTINGS.UPDATED_AT, now)
                .execute();
        return writeDsl.selectFrom(KoboUserSettings.KOBO_USER_SETTINGS)
                .where(KoboUserSettings.KOBO_USER_SETTINGS.USER_ID.eq(userId))
                .fetchOne();
    }

    private KoboSettingsView toView(DSLContext dsl, KoboUserSettingsRecord r) {
        String rawToken = crypto.decrypt(r.getTokenEnc());
        Long syncedCount = dsl.selectCount().from(KoboSyncedBooks.KOBO_SYNCED_BOOKS)
                .where(KoboSyncedBooks.KOBO_SYNCED_BOOKS.USER_ID.eq(r.getUserId()))
                .and(KoboSyncedBooks.KOBO_SYNCED_BOOKS.IS_REMOVED.eq(0))
                .fetchOne(0, Long.class);
        return new KoboSettingsView(
                rawToken,
                "/api/kobo/" + rawToken,
                r.getProxyEnabled() == 1,
                r.getAutoSyncAllShelves() == 1,
                r.getConvertToKepub() == 1,
                r.getConvertCbxToKepub() == 1,
                r.getCbxJpegQuality(),
                r.getProgressMinThreshold(),
                r.getProgressFinishedThreshold(),
                r.getForceFullSync() == 1,
                r.getLastSyncAt(),
                syncedCount == null ? 0L : syncedCount
        );
    }

    private void assertKoboAllowed(YolkPrincipal principal) {
        if (principal.isRequesterOnly()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requester accounts cannot use Kobo Sync");
        }
        if (!principal.has(Permission.CAN_SYNC_KOBO)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_SYNC_KOBO permission");
        }
    }

    private String encodeSyncToken(String snapshotId, String syncedAt, int count) {
        try {
            String json = objectMapper.writeValueAsString(Map.of(
                    "snapshotId", snapshotId,
                    "syncedAt", syncedAt,
                    "count", count
            ));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return snapshotId;
        }
    }

    private static String stripTagPrefix(String tagId) {
        if (tagId == null) return "";
        return tagId.startsWith("shelf:") ? tagId.substring(6) : tagId;
    }

    private static String sanitizeFilename(String title) {
        String base = (title == null || title.isBlank()) ? "book" : title.replaceAll("[^a-zA-Z0-9._-]+", "_");
        return base.length() > 80 ? base.substring(0, 80) : base;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractListOfMaps(Object obj) {
        if (!(obj instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static Double asDouble(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
