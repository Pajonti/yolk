package eu.pajonti.yolk.requests;

import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.RequestsRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.metadata.MetadataAggregatorService;
import eu.pajonti.yolk.metadata.MetadataCandidate;
import eu.pajonti.yolk.metadata.MetadataQuery;
import eu.pajonti.yolk.notifications.NotificationEventType;
import eu.pajonti.yolk.notifications.NotificationOutboxService;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/**
 * User book/author requests workflow:
 * - Isolated /api/v1/requests/search accessible even to cloisonné REQUESTER accounts
 * - Pending cap per user (default 25)
 * - Tri-state auto-approval (user true / false / null->global default) + UTC daily quota
 * - Format widening on existing catalog works without duplicating the Work row
 * - Delegated `forUser` API-key submissions (Seerr / external request portals)
 * - Persistent Outbox notifications (REQUEST_CREATED, REQUEST_RESOLVED) + WS REQUEST_UPDATED
 */
@Service
public class RequestService {

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final MetadataAggregatorService metadataAggregator;
    private final SettingsRegistry settingsRegistry;
    private final NotificationOutboxService notificationOutbox;
    private final RealtimeEventBus eventBus;
    private final AuditService auditService;

    public RequestService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            MetadataAggregatorService metadataAggregator,
            SettingsRegistry settingsRegistry,
            NotificationOutboxService notificationOutbox,
            RealtimeEventBus eventBus,
            AuditService auditService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.metadataAggregator = metadataAggregator;
        this.settingsRegistry = settingsRegistry;
        this.notificationOutbox = notificationOutbox;
        this.eventBus = eventBus;
        this.auditService = auditService;
    }

    public record RequestSearchItem(
            String provider,
            String foreignId,
            String title,
            String authorName,
            String coverUrl,
            Integer publishedYear,
            String language,
            String existingWorkId,
            String existingMediaMode,
            boolean alreadyInCatalog
    ) {}

    public record CreateRequestInput(
            String kind,            // BOOK | AUTHOR
            String foreignId,
            String provider,
            String title,
            String authorName,
            String coverUrl,
            String mediaMode,       // EBOOK | AUDIOBOOK | BOTH
            String language,
            String forUser,         // Optional delegated username (API key / CAN_MANAGE_REQUESTS)
            String existingWorkId
    ) {}

    public record RequestView(
            String id,
            String userId,
            String username,
            String requestedForUsername,
            String kind,
            String foreignId,
            String provider,
            String title,
            String authorName,
            String coverUrl,
            String mediaMode,
            String language,
            String status,
            boolean autoApproved,
            String reviewerId,
            String reviewerNote,
            String workId,
            String createdAt,
            String resolvedAt,
            String updatedAt
    ) {}

    public List<RequestSearchItem> searchForRequest(String query, boolean includeExternal) {
        if (!settingsRegistry.getBoolean("requests.enabled")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User requests module is disabled");
        }
        String q = query == null ? "" : query.trim();
        if (q.isBlank()) return List.of();

        List<RequestSearchItem> results = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        // 1. Search local catalog safely (exposing ONLY title/author/mediaMode, never paths or files)
        String likePattern = "%" + q.toLowerCase(Locale.ROOT) + "%";
        var localWorks = readDsl.select(Works.WORKS.ID, Works.WORKS.TITLE, Works.WORKS.PUBLISHED_YEAR, Works.WORKS.LANGUAGE, Works.WORKS.MEDIA_MODE, Works.WORKS.FTS_AUTHORS_TEXT)
                .from(Works.WORKS)
                .where(Works.WORKS.DELETED_AT.isNull())
                .and(DSL.lower(Works.WORKS.TITLE).like(likePattern).or(DSL.lower(Works.WORKS.FTS_AUTHORS_TEXT).like(likePattern)))
                .limit(15)
                .fetch();

        for (var w : localWorks) {
            String key = TextNormalizer.foldForSearch(w.value2()) + "|" + TextNormalizer.foldForSearch(w.value6());
            seenKeys.add(key);
            results.add(new RequestSearchItem(
                    "LOCAL", w.value1(), w.value2(), w.value6(), null, w.value3(), w.value4(),
                    w.value1(), w.value5(), true
            ));
        }

        // 2. External metadata lookup
        if (includeExternal) {
            try {
                List<MetadataCandidate> ext = metadataAggregator.searchAll(new MetadataQuery(q, null, null, null, "BOOK", null, null), null);
                for (MetadataCandidate c : ext) {
                    if (c.title() == null || c.title().isBlank()) continue;
                    String author = c.authors().isEmpty() ? "" : c.authors().getFirst();
                    String key = TextNormalizer.foldForSearch(c.title()) + "|" + TextNormalizer.foldForSearch(author);
                    if (!seenKeys.add(key)) continue;
                    results.add(new RequestSearchItem(
                            c.provider(), c.externalId(), c.title(), author, c.coverUrl(),
                            c.publishedYear(), c.language(), null, null, false
                    ));
                    if (results.size() >= 30) break;
                }
            } catch (Exception ignored) {
                // External providers may be offline in air-gapped environments
            }
        }
        return results;
    }

    @Transactional
    public RequestView createRequest(YolkPrincipal principal, CreateRequestInput input) {
        if (!settingsRegistry.getBoolean("requests.enabled")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User requests module is disabled");
        }
        if (input == null || input.title() == null || input.title().isBlank()) {
            throw new IllegalArgumentException("title is required");
        }

        String delegatedFor = null;
        if (input.forUser() != null && !input.forUser().isBlank()) {
            if (!principal.has(Permission.CAN_MANAGE_REQUESTS) && !principal.isAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Delegated forUser requests require CAN_MANAGE_REQUESTS");
            }
            delegatedFor = input.forUser().trim();
        }

        int maxPending = settingsRegistry.getInt("requests.max_pending_per_user");
        Integer currentPending = writeDsl.selectCount()
                .from(Requests.REQUESTS)
                .where(Requests.REQUESTS.USER_ID.eq(principal.userId()))
                .and(Requests.REQUESTS.STATUS.eq("PENDING"))
                .fetchOneInto(Integer.class);
        if (currentPending != null && currentPending >= maxPending && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Pending request limit reached (" + maxPending + " pending requests max)");
        }

        String kind = "AUTHOR".equalsIgnoreCase(input.kind()) ? "AUTHOR" : "BOOK";
        String mediaMode = normalizeMediaMode(input.mediaMode());
        String language = (input.language() == null || input.language().isBlank()) ? "fr" : input.language().trim().toLowerCase(Locale.ROOT);
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();

        boolean autoApprove = shouldAutoApprove(principal);
        String status = autoApprove ? "APPROVED" : "PENDING";
        String resolvedAt = autoApprove ? now : null;

        writeDsl.insertInto(Requests.REQUESTS)
                .set(Requests.REQUESTS.ID, id)
                .set(Requests.REQUESTS.USER_ID, principal.userId())
                .set(Requests.REQUESTS.REQUESTED_FOR_USERNAME, delegatedFor)
                .set(Requests.REQUESTS.KIND, kind)
                .set(Requests.REQUESTS.FOREIGN_ID, blankToNull(input.foreignId()))
                .set(Requests.REQUESTS.PROVIDER, blankToNull(input.provider()))
                .set(Requests.REQUESTS.TITLE, input.title().trim())
                .set(Requests.REQUESTS.AUTHOR_NAME, blankToNull(input.authorName()))
                .set(Requests.REQUESTS.COVER_URL, blankToNull(input.coverUrl()))
                .set(Requests.REQUESTS.MEDIA_MODE, mediaMode)
                .set(Requests.REQUESTS.LANGUAGE, language)
                .set(Requests.REQUESTS.STATUS, status)
                .set(Requests.REQUESTS.AUTO_APPROVED, autoApprove ? 1 : 0)
                .set(Requests.REQUESTS.WORK_ID, blankToNull(input.existingWorkId()))
                .set(Requests.REQUESTS.CREATED_AT, now)
                .set(Requests.REQUESTS.RESOLVED_AT, resolvedAt)
                .set(Requests.REQUESTS.UPDATED_AT, now)
                .execute();

        String linkedWorkId = input.existingWorkId();
        if (autoApprove) {
            linkedWorkId = materializeApprovedRequest(id, kind, input.title().trim(), input.authorName(), mediaMode, language, input.existingWorkId());
            notificationOutbox.enqueueOn(writeDsl, NotificationEventType.REQUEST_RESOLVED,
                    "Requête auto-approuvée : {{title}}",
                    "La requête de {{user}} pour {{title}} ({{mediaMode}}) a été approuvée automatiquement.",
                    Map.of("title", input.title().trim(), "user", delegatedFor != null ? delegatedFor : principal.username(), "mediaMode", mediaMode, "status", "APPROVED"));
        } else {
            notificationOutbox.enqueueOn(writeDsl, NotificationEventType.REQUEST_CREATED,
                    "Nouvelle requête : {{title}}",
                    "{{user}} a demandé {{title}} ({{mediaMode}} / {{language}}).",
                    Map.of("title", input.title().trim(), "user", delegatedFor != null ? delegatedFor : principal.username(), "mediaMode", mediaMode, "language", language));
        }

        auditService.record(AuditAction.REQUEST_CREATED, "INFO", principal, "request", id, null, null,
                Map.of("title", input.title(), "mediaMode", mediaMode, "autoApproved", autoApprove, "forUser", delegatedFor == null ? "" : delegatedFor));

        RequestView view = fetchViewOn(writeDsl, id);
        broadcastRequestUpdate(view);
        return view;
    }

    @Transactional
    public RequestView approveRequest(String requestId, YolkPrincipal reviewer, String note) {
        RequestsRecord req = writeDsl.selectFrom(Requests.REQUESTS).where(Requests.REQUESTS.ID.eq(requestId)).fetchOne();
        if (req == null) throw new IllegalArgumentException("Request not found: " + requestId);
        if (!"PENDING".equals(req.getStatus())) {
            throw new IllegalStateException("Request is already " + req.getStatus());
        }

        String workId = materializeApprovedRequest(
                requestId, req.getKind(), req.getTitle(), req.getAuthorName(), req.getMediaMode(), req.getLanguage(), req.getWorkId()
        );
        String now = Instant.now().toString();
        writeDsl.update(Requests.REQUESTS)
                .set(Requests.REQUESTS.STATUS, "APPROVED")
                .set(Requests.REQUESTS.REVIEWER_ID, reviewer.userId())
                .set(Requests.REQUESTS.REVIEWER_NOTE, blankToNull(note))
                .set(Requests.REQUESTS.WORK_ID, workId)
                .set(Requests.REQUESTS.RESOLVED_AT, now)
                .set(Requests.REQUESTS.UPDATED_AT, now)
                .where(Requests.REQUESTS.ID.eq(requestId))
                .execute();

        notificationOutbox.enqueueOn(writeDsl, NotificationEventType.REQUEST_RESOLVED,
                "Requête approuvée : {{title}}",
                "Votre requête pour {{title}} ({{mediaMode}}) a été approuvée.",
                Map.of("title", req.getTitle(), "mediaMode", req.getMediaMode(), "status", "APPROVED"));
        auditService.record(AuditAction.REQUEST_APPROVED, "INFO", reviewer, "request", requestId, null, null,
                Map.of("title", req.getTitle(), "workId", workId == null ? "" : workId));

        RequestView view = fetchViewOn(writeDsl, requestId);
        broadcastRequestUpdate(view);
        return view;
    }

    @Transactional
    public RequestView declineRequest(String requestId, YolkPrincipal reviewer, String note) {
        RequestsRecord req = writeDsl.selectFrom(Requests.REQUESTS).where(Requests.REQUESTS.ID.eq(requestId)).fetchOne();
        if (req == null) throw new IllegalArgumentException("Request not found: " + requestId);
        String now = Instant.now().toString();
        writeDsl.update(Requests.REQUESTS)
                .set(Requests.REQUESTS.STATUS, "DECLINED")
                .set(Requests.REQUESTS.REVIEWER_ID, reviewer.userId())
                .set(Requests.REQUESTS.REVIEWER_NOTE, blankToNull(note))
                .set(Requests.REQUESTS.RESOLVED_AT, now)
                .set(Requests.REQUESTS.UPDATED_AT, now)
                .where(Requests.REQUESTS.ID.eq(requestId))
                .execute();

        notificationOutbox.enqueueOn(writeDsl, NotificationEventType.REQUEST_RESOLVED,
                "Requête refusée : {{title}}",
                "Votre requête pour {{title}} a été refusée. {{note}}",
                Map.of("title", req.getTitle(), "status", "DECLINED", "note", note == null ? "" : note));
        auditService.record(AuditAction.REQUEST_DECLINED, "INFO", reviewer, "request", requestId, null, null,
                Map.of("title", req.getTitle(), "note", note == null ? "" : note));

        RequestView view = fetchViewOn(writeDsl, requestId);
        broadcastRequestUpdate(view);
        return view;
    }

    @Transactional
    public void cancelRequest(String requestId, YolkPrincipal principal) {
        RequestsRecord req = writeDsl.selectFrom(Requests.REQUESTS).where(Requests.REQUESTS.ID.eq(requestId)).fetchOne();
        if (req == null) return;
        boolean canManage = principal.isAdmin() || principal.has(Permission.CAN_MANAGE_REQUESTS);
        if (!canManage && !req.getUserId().equals(principal.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot cancel another user's request");
        }
        writeDsl.deleteFrom(Requests.REQUESTS).where(Requests.REQUESTS.ID.eq(requestId)).execute();
    }

    public List<RequestView> listRequests(YolkPrincipal principal, String statusFilter) {
        boolean canManage = principal.isAdmin() || principal.has(Permission.CAN_MANAGE_REQUESTS);
        var cond = canManage ? DSL.trueCondition() : Requests.REQUESTS.USER_ID.eq(principal.userId());
        if (statusFilter != null && !statusFilter.isBlank()) {
            cond = cond.and(Requests.REQUESTS.STATUS.eq(statusFilter.trim().toUpperCase(Locale.ROOT)));
        }
        return readDsl.select(Requests.REQUESTS.fields())
                .select(Users.USERS.USERNAME)
                .from(Requests.REQUESTS)
                .leftJoin(Users.USERS).on(Users.USERS.ID.eq(Requests.REQUESTS.USER_ID))
                .where(cond)
                .orderBy(Requests.REQUESTS.CREATED_AT.desc())
                .limit(200)
                .fetch(r -> toView(r.into(Requests.REQUESTS), r.get(Users.USERS.USERNAME)));
    }

    /**
     * Tri-state auto-approve resolution + UTC daily quota check:
     * - user.auto_approve_requests == 0 -> always false
     * - user.auto_approve_requests == 1 or permission CAN_AUTO_APPROVE_REQUEST -> eligible
     * - user.auto_approve_requests == null -> inherits global `requests.auto_approve_default`
     * Then checks UTC day count against user.auto_approve_daily_limit (or global default).
     */
    private boolean shouldAutoApprove(YolkPrincipal principal) {
        if (principal.isAdmin()) return true;
        UsersRecord user = writeDsl.selectFrom(Users.USERS).where(Users.USERS.ID.eq(principal.userId())).fetchOne();
        if (user == null) return false;

        boolean eligible;
        if (user.getAutoApproveRequests() != null) {
            eligible = user.getAutoApproveRequests() == 1;
        } else if (principal.has(Permission.CAN_AUTO_APPROVE_REQUEST)) {
            eligible = true;
        } else {
            eligible = settingsRegistry.getBoolean("requests.auto_approve_default");
        }
        if (!eligible) return false;

        int dailyLimit = (user.getAutoApproveDailyLimit() != null && user.getAutoApproveDailyLimit() > 0)
                ? user.getAutoApproveDailyLimit()
                : settingsRegistry.getInt("requests.default_daily_auto_approve_limit");
        String utcDayStart = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        Integer todayCount = writeDsl.selectCount()
                .from(Requests.REQUESTS)
                .where(Requests.REQUESTS.USER_ID.eq(principal.userId()))
                .and(Requests.REQUESTS.AUTO_APPROVED.eq(1))
                .and(Requests.REQUESTS.CREATED_AT.ge(utcDayStart))
                .fetchOneInto(Integer.class);
        return todayCount == null || todayCount < dailyLimit;
    }

    /**
     * Materializes an approved request:
     * - For BOOK: checks if a matching Work already exists (by explicit workId or normalized title+author);
     *   if found, performs FORMAT WIDENING (e.g. EBOOK + AUDIOBOOK -> BOTH) without duplicating the Work!
     *   Otherwise inserts a new monitored WANTED Work into the first matching library.
     * - For AUTHOR: upserts a monitored Contributor (`monitor_mode = 'all'`).
     */
    private String materializeApprovedRequest(
            String requestId, String kind, String title, String authorName, String requestedMediaMode, String language, String explicitWorkId
    ) {
        String now = Instant.now().toString();
        if ("AUTHOR".equalsIgnoreCase(kind)) {
            String norm = TextNormalizer.foldForSearch(title);
            var existingAuthor = writeDsl.selectFrom(Contributors.CONTRIBUTORS)
                    .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(norm))
                    .limit(1)
                    .fetchOne();
            if (existingAuthor != null) {
                writeDsl.update(Contributors.CONTRIBUTORS)
                        .set(Contributors.CONTRIBUTORS.MONITORED, 1)
                        .set(Contributors.CONTRIBUTORS.MONITOR_MODE, "all")
                        .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, requestedMediaMode)
                        .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                        .where(Contributors.CONTRIBUTORS.ID.eq(existingAuthor.getId()))
                        .execute();
            } else {
                writeDsl.insertInto(Contributors.CONTRIBUTORS)
                        .set(Contributors.CONTRIBUTORS.ID, UUID.randomUUID().toString())
                        .set(Contributors.CONTRIBUTORS.NAME, title)
                        .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(title))
                        .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, norm)
                        .set(Contributors.CONTRIBUTORS.MONITORED, 1)
                        .set(Contributors.CONTRIBUTORS.MONITOR_MODE, "all")
                        .set(Contributors.CONTRIBUTORS.PREFERRED_MEDIA_MODE, requestedMediaMode)
                        .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                        .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                        .execute();
            }
            return null;
        }

        // BOOK request: find existing work for format widening before creating a new one
        WorksRecord existingWork = null;
        if (explicitWorkId != null && !explicitWorkId.isBlank()) {
            existingWork = writeDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(explicitWorkId)).fetchOne();
        }
        if (existingWork == null) {
            String sortKey = TextNormalizer.titleSortKey(title);
            existingWork = writeDsl.selectFrom(Works.WORKS)
                    .where(Works.WORKS.SORT_TITLE.eq(sortKey))
                    .and(Works.WORKS.DELETED_AT.isNull())
                    .limit(1)
                    .fetchOne();
        }

        if (existingWork != null) {
            // Format widening without duplicating Work!
            String widenedMode = widenMediaMode(existingWork.getMediaMode(), requestedMediaMode);
            writeDsl.update(Works.WORKS)
                    .set(Works.WORKS.MEDIA_MODE, widenedMode)
                    .set(Works.WORKS.MONITORED, 1)
                    .set(Works.WORKS.EXCLUDED, 0)
                    .set(Works.WORKS.ACQUISITION_STATUS, "WANTED")
                    .set(Works.WORKS.UPDATED_AT, now)
                    .where(Works.WORKS.ID.eq(existingWork.getId()))
                    .execute();
            writeDsl.update(Requests.REQUESTS)
                    .set(Requests.REQUESTS.WORK_ID, existingWork.getId())
                    .where(Requests.REQUESTS.ID.eq(requestId))
                    .execute();
            return existingWork.getId();
        }

        String targetLibraryId = writeDsl.select(Libraries.LIBRARIES.ID)
                .from(Libraries.LIBRARIES)
                .orderBy(Libraries.LIBRARIES.DISPLAY_ORDER.asc())
                .limit(1)
                .fetchOneInto(String.class);
        if (targetLibraryId == null) {
            return null; // No library created yet
        }

        String newWorkId = UUID.randomUUID().toString();
        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, newWorkId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, targetLibraryId)
                .set(Works.WORKS.MEDIA_MODE, requestedMediaMode)
                .set(Works.WORKS.TITLE, TextNormalizer.toCanonicalNfc(title))
                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                .set(Works.WORKS.LANGUAGE, language)
                .set(Works.WORKS.MONITORED, 1)
                .set(Works.WORKS.ACQUISITION_STATUS, "WANTED")
                .set(Works.WORKS.FTS_AUTHORS_TEXT, authorName == null ? "" : authorName)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();

        if (authorName != null && !authorName.isBlank()) {
            String normAuth = TextNormalizer.foldForSearch(authorName);
            String authorId = writeDsl.select(Contributors.CONTRIBUTORS.ID)
                    .from(Contributors.CONTRIBUTORS)
                    .where(Contributors.CONTRIBUTORS.NORMALIZED_NAME.eq(normAuth))
                    .limit(1)
                    .fetchOneInto(String.class);
            if (authorId == null) {
                authorId = UUID.randomUUID().toString();
                writeDsl.insertInto(Contributors.CONTRIBUTORS)
                        .set(Contributors.CONTRIBUTORS.ID, authorId)
                        .set(Contributors.CONTRIBUTORS.NAME, TextNormalizer.toCanonicalNfc(authorName))
                        .set(Contributors.CONTRIBUTORS.SORT_NAME, TextNormalizer.authorSortName(authorName))
                        .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, normAuth)
                        .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                        .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                        .execute();
            }
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, newWorkId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, authorId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, "AUTHOR")
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, 0)
                    .onConflictDoNothing()
                    .execute();
        }

        writeDsl.update(Requests.REQUESTS)
                .set(Requests.REQUESTS.WORK_ID, newWorkId)
                .where(Requests.REQUESTS.ID.eq(requestId))
                .execute();
        return newWorkId;
    }

    public static String widenMediaMode(String existingMode, String requestedMode) {
        String ex = existingMode == null ? "EBOOK" : existingMode.toUpperCase(Locale.ROOT);
        String req = requestedMode == null ? "EBOOK" : requestedMode.toUpperCase(Locale.ROOT);
        if ("BOTH".equals(ex) || "BOTH".equals(req)) return "BOTH";
        if (("EBOOK".equals(ex) && "AUDIOBOOK".equals(req)) || ("AUDIOBOOK".equals(ex) && "EBOOK".equals(req))) {
            return "BOTH";
        }
        return ex;
    }

    private RequestView fetchViewOn(DSLContext dsl, String id) {
        var row = dsl.select(Requests.REQUESTS.fields())
                .select(Users.USERS.USERNAME)
                .from(Requests.REQUESTS)
                .leftJoin(Users.USERS).on(Users.USERS.ID.eq(Requests.REQUESTS.USER_ID))
                .where(Requests.REQUESTS.ID.eq(id))
                .fetchOne();
        return toView(row.into(Requests.REQUESTS), row.get(Users.USERS.USERNAME));
    }

    private RequestView toView(RequestsRecord r, String username) {
        return new RequestView(
                r.getId(), r.getUserId(), username, r.getRequestedForUsername(), r.getKind(),
                r.getForeignId(), r.getProvider(), r.getTitle(), r.getAuthorName(), r.getCoverUrl(),
                r.getMediaMode(), r.getLanguage(), r.getStatus(), r.getAutoApproved() == 1,
                r.getReviewerId(), r.getReviewerNote(), r.getWorkId(),
                r.getCreatedAt(), r.getResolvedAt(), r.getUpdatedAt()
        );
    }

    private void broadcastRequestUpdate(RequestView view) {
        eventBus.sendToUser(view.userId(), "REQUEST_UPDATED", view);
        eventBus.sendToPermission(Permission.CAN_MANAGE_REQUESTS, "REQUEST_UPDATED", view);
    }

    private static String normalizeMediaMode(String mode) {
        if (mode == null || mode.isBlank()) return "EBOOK";
        String up = mode.trim().toUpperCase(Locale.ROOT);
        if (!List.of("EBOOK", "AUDIOBOOK", "BOTH").contains(up)) {
            throw new IllegalArgumentException("mediaMode must be EBOOK, AUDIOBOOK or BOTH");
        }
        return up;
    }

    private static String blankToNull(String s) { return (s == null || s.isBlank()) ? null : s.trim(); }
}
