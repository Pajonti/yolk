package eu.pajonti.yolk.protocols.hardcover;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.bridge.EpubSpineAnalyzer;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.*;

/**
 * Hardcover.app GraphQL Sync Service (REQ-12-07):
 * - Per-user AES-256-GCM encrypted API token & toggles (syncProgress, syncAnnotations, autoFetchIds).
 * - Pushes reading status, page progress (from Triple Bridge), rating & non-blacklisted Notebook annotations.
 * - Strictly honors per-work hardcover_blacklist_progress & hardcover_blacklist_annotations.
 * - Auto-Fetch IDs job searching Hardcover GraphQL and populating hardcover_match_queue for user review.
 */
@Service
public class HardcoverSyncService {

    private static final Logger log = LoggerFactory.getLogger(HardcoverSyncService.class);

    public record HardcoverSettingsView(
            boolean hasApiToken,
            boolean syncProgress,
            boolean syncAnnotations,
            boolean autoFetchIds,
            String lastSyncedAt,
            String lastError
    ) {}

    public record UpdateHardcoverSettingsInput(
            String apiToken,
            Boolean clearToken,
            Boolean syncProgress,
            Boolean syncAnnotations,
            Boolean autoFetchIds
    ) {}

    public record WorkBlacklistInput(
            Boolean blacklistProgress,
            Boolean blacklistAnnotations
    ) {}

    public record WorkBlacklistView(
            String workId,
            boolean blacklistProgress,
            boolean blacklistAnnotations,
            String hardcoverId
    ) {}

    public record SyncWorkResult(
            String workId,
            String hardcoverBookId,
            boolean progressPushed,
            int annotationsPushed,
            String skippedReason
    ) {}

    public record MatchCandidateView(
            String id,
            String workId,
            String workTitle,
            String candidateHardcoverId,
            String candidateSlug,
            String candidateTitle,
            String candidateAuthor,
            double confidence,
            String status,
            String createdAt,
            String reviewedAt
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final SettingsRegistry settingsRegistry;
    private final SecretCryptoService crypto;
    private final CatalogSecurityScope securityScope;
    private final SsrfGuard ssrfGuard;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public HardcoverSyncService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            SettingsRegistry settingsRegistry,
            SecretCryptoService crypto,
            CatalogSecurityScope securityScope,
            SsrfGuard ssrfGuard,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.settingsRegistry = settingsRegistry;
        this.crypto = crypto;
        this.securityScope = securityScope;
        this.ssrfGuard = ssrfGuard;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    public HardcoverSettingsView getSettings(YolkPrincipal principal) {
        assertAllowed(principal);
        HardcoverUserSettingsRecord r = readDsl.selectFrom(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne();
        if (r == null) {
            return new HardcoverSettingsView(false, true, true, false, null, null);
        }
        return toView(r);
    }

    @Transactional
    public HardcoverSettingsView updateSettings(YolkPrincipal principal, UpdateHardcoverSettingsInput in) {
        assertAllowed(principal);
        String now = Instant.now().toString();
        HardcoverUserSettingsRecord existing = writeDsl.selectFrom(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne();

        if (existing == null) {
            String enc = (in.apiToken() != null && !in.apiToken().isBlank()) ? crypto.encrypt(in.apiToken().trim()) : null;
            writeDsl.insertInto(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID, principal.userId())
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.API_TOKEN_ENC, enc)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.SYNC_PROGRESS, in.syncProgress() == null || in.syncProgress() ? 1 : 0)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.SYNC_ANNOTATIONS, in.syncAnnotations() == null || in.syncAnnotations() ? 1 : 0)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.AUTO_FETCH_IDS, Boolean.TRUE.equals(in.autoFetchIds()) ? 1 : 0)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.UPDATED_AT, now)
                    .execute();
        } else {
            var upd = writeDsl.update(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.UPDATED_AT, now);
            if (Boolean.TRUE.equals(in.clearToken())) {
                upd = upd.set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.API_TOKEN_ENC, (String) null);
            } else if (in.apiToken() != null && !in.apiToken().isBlank()) {
                upd = upd.set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.API_TOKEN_ENC, crypto.encrypt(in.apiToken().trim()));
            }
            if (in.syncProgress() != null) upd = upd.set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.SYNC_PROGRESS, in.syncProgress() ? 1 : 0);
            if (in.syncAnnotations() != null) upd = upd.set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.SYNC_ANNOTATIONS, in.syncAnnotations() ? 1 : 0);
            if (in.autoFetchIds() != null) upd = upd.set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.AUTO_FETCH_IDS, in.autoFetchIds() ? 1 : 0);
            upd.where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).execute();
        }
        return toView(writeDsl.selectFrom(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne());
    }

    public WorkBlacklistView getWorkBlacklist(YolkPrincipal principal, String workId) {
        assertAllowed(principal);
        requireVisibleWork(principal, workId);
        return getWorkBlacklistOn(readDsl, principal, workId);
    }

    private WorkBlacklistView getWorkBlacklistOn(DSLContext dsl, YolkPrincipal principal, String workId) {
        UserWorkProgressRecord wp = dsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId))
                .fetchOne();
        String hcId = findHardcoverIdOn(dsl, workId);
        return new WorkBlacklistView(
                workId,
                wp != null && wp.getHardcoverBlacklistProgress() == 1,
                wp != null && wp.getHardcoverBlacklistAnnotations() == 1,
                hcId
        );
    }

    @Transactional
    public WorkBlacklistView updateWorkBlacklist(YolkPrincipal principal, String workId, WorkBlacklistInput in) {
        assertAllowed(principal);
        requireVisibleWork(principal, workId);
        String now = Instant.now().toString();
        UserWorkProgressRecord existing = writeDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId))
                .fetchOne();
        if (existing == null) {
            writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, principal.userId())
                    .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "UNREAD")
                    .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, 0.0)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.HARDCOVER_BLACKLIST_PROGRESS, Boolean.TRUE.equals(in.blacklistProgress()) ? 1 : 0)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.HARDCOVER_BLACKLIST_ANNOTATIONS, Boolean.TRUE.equals(in.blacklistAnnotations()) ? 1 : 0)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                    .execute();
        } else {
            var upd = writeDsl.update(UserWorkProgress.USER_WORK_PROGRESS)
                    .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now);
            if (in.blacklistProgress() != null) {
                upd = upd.set(UserWorkProgress.USER_WORK_PROGRESS.HARDCOVER_BLACKLIST_PROGRESS, in.blacklistProgress() ? 1 : 0);
            }
            if (in.blacklistAnnotations() != null) {
                upd = upd.set(UserWorkProgress.USER_WORK_PROGRESS.HARDCOVER_BLACKLIST_ANNOTATIONS, in.blacklistAnnotations() ? 1 : 0);
            }
            upd.where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                    .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId))
                    .execute();
        }
        return getWorkBlacklistOn(writeDsl, principal, workId);
    }

    @Transactional
    public SyncWorkResult syncWork(YolkPrincipal principal, String workId) {
        assertAllowed(principal);
        WorksRecord work = requireVisibleWork(principal, workId);
        HardcoverUserSettingsRecord cfg = readDsl.selectFrom(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne();
        if (cfg == null || cfg.getApiTokenEnc() == null || cfg.getApiTokenEnc().isBlank()) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Hardcover API token is not configured");
        }
        String token = crypto.decrypt(cfg.getApiTokenEnc());
        String hcBookId = findHardcoverId(workId);
        if (hcBookId == null || hcBookId.isBlank()) {
            return new SyncWorkResult(workId, null, false, 0, "Work has no linked Hardcover book ID");
        }

        UserWorkProgressRecord wp = readDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(workId))
                .fetchOne();

        boolean progressBlacklisted = wp != null && wp.getHardcoverBlacklistProgress() == 1;
        boolean annBlacklisted = wp != null && wp.getHardcoverBlacklistAnnotations() == 1;
        boolean pushedProgress = false;
        int pushedAnnotations = 0;

        try {
            if (cfg.getSyncProgress() == 1 && !progressBlacklisted && wp != null) {
                int hcStatusId = mapReadStatusToHardcoverId(wp.getReadStatus());
                int page = EpubSpineAnalyzer.toHardcoverPage(work.getPageCount(), wp.getProgressPercent());
                String mutation = """
                        mutation SyncUserBook($bookId: Int!, $statusId: Int!, $page: Int, $rating: numeric) {
                          insert_user_book(object: {book_id: $bookId, status_id: $statusId, rating: $rating}) { id }
                          update_user_book_read(book_id: $bookId, progress_pages: $page) { id }
                        }
                        """;
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("bookId", parseIntOrString(hcBookId));
                vars.put("statusId", hcStatusId);
                vars.put("page", page);
                if (wp.getPersonalRating() != null) vars.put("rating", wp.getPersonalRating());
                executeGraphQl(token, mutation, vars);
                pushedProgress = true;
            }

            if (cfg.getSyncAnnotations() == 1 && !annBlacklisted) {
                List<NotebookEntriesRecord> entries = readDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                        .where(NotebookEntries.NOTEBOOK_ENTRIES.USER_ID.eq(principal.userId()))
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.WORK_ID.eq(workId))
                        .and(NotebookEntries.NOTEBOOK_ENTRIES.HARDCOVER_JOURNAL_ID.isNull())
                        .fetch();
                for (NotebookEntriesRecord e : entries) {
                    String content = buildJournalEntry(e);
                    if (content.isBlank()) continue;
                    String annMutation = """
                            mutation InsertJournal($bookId: Int!, $entry: String!) {
                              insert_reading_journal(object: {book_id: $bookId, event: "quote", entry: $entry}) { id }
                            }
                            """;
                    JsonNode resp = executeGraphQl(token, annMutation, Map.of("bookId", parseIntOrString(hcBookId), "entry", content));
                    String journalId = resp.path("data").path("insert_reading_journal").path("id").asText("");
                    if (journalId.isBlank()) journalId = "synced-" + UUID.randomUUID();
                    writeDsl.update(NotebookEntries.NOTEBOOK_ENTRIES)
                            .set(NotebookEntries.NOTEBOOK_ENTRIES.HARDCOVER_JOURNAL_ID, journalId)
                            .where(NotebookEntries.NOTEBOOK_ENTRIES.ID.eq(e.getId()))
                            .execute();
                    pushedAnnotations++;
                }
            }

            String now = Instant.now().toString();
            writeDsl.update(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.LAST_SYNCED_AT, now)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.LAST_ERROR, (String) null)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.UPDATED_AT, now)
                    .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId()))
                    .execute();

            auditService.record(AuditAction.HARDCOVER_SYNCED, "SUCCESS", principal, "work", workId,
                    null, null, Map.of("hardcoverBookId", hcBookId, "progressPushed", pushedProgress, "annotationsPushed", pushedAnnotations));

            String skipReason = (!pushedProgress && progressBlacklisted && pushedAnnotations == 0 && annBlacklisted)
                    ? "Work is blacklisted for both progress and annotations" : null;
            return new SyncWorkResult(workId, hcBookId, pushedProgress, pushedAnnotations, skipReason);
        } catch (Exception e) {
            writeDsl.update(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                    .set(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.LAST_ERROR, e.getMessage())
                    .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId()))
                    .execute();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Hardcover sync failed: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Auto-Fetch Hardcover IDs + Review Queue
    // -------------------------------------------------------------------------

    @Transactional
    public List<MatchCandidateView> runAutoFetchIds(YolkPrincipal principal, int maxWorks) {
        assertAllowed(principal);
        HardcoverUserSettingsRecord cfg = readDsl.selectFrom(HardcoverUserSettings.HARDCOVER_USER_SETTINGS)
                .where(HardcoverUserSettings.HARDCOVER_USER_SETTINGS.USER_ID.eq(principal.userId())).fetchOne();
        if (cfg == null || cfg.getApiTokenEnc() == null || cfg.getApiTokenEnc().isBlank()) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Hardcover API token is not configured");
        }
        String token = crypto.decrypt(cfg.getApiTokenEnc());

        List<WorksRecord> unmatched = readDsl.selectFrom(Works.WORKS)
                .where(securityScope.visibleWorksCondition(principal))
                .and(DSL.notExists(DSL.selectOne().from(WorkIdentifiers.WORK_IDENTIFIERS)
                        .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(Works.WORKS.ID)
                                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.eq("hardcover")))))
                .limit(Math.clamp(maxWorks <= 0 ? 10 : maxWorks, 1, 50))
                .fetch();

        String now = Instant.now().toString();
        String searchQuery = """
                query SearchBooks($q: String!) {
                  search(query: $q, query_type: "Book", per_page: 3, page: 1) { results }
                }
                """;
        for (WorksRecord w : unmatched) {
            try {
                JsonNode root = executeGraphQl(token, searchQuery, Map.of("q", w.getTitle()));
                JsonNode hits = root.path("data").path("search").path("results").path("hits");
                if (!hits.isArray()) continue;
                for (JsonNode h : hits) {
                    JsonNode doc = h.path("document");
                    String candId = doc.path("id").asText("");
                    String candTitle = doc.path("title").asText("");
                    if (candId.isBlank() || candTitle.isBlank()) continue;
                    String candSlug = doc.path("slug").asText(null);
                    String candAuthor = doc.path("author_names").isArray() && !doc.path("author_names").isEmpty()
                            ? doc.path("author_names").get(0).asText(null) : null;
                    double conf = candTitle.equalsIgnoreCase(w.getTitle()) ? 0.95 : 0.72;

                    writeDsl.insertInto(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.ID, UUID.randomUUID().toString())
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.WORK_ID, w.getId())
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_HARDCOVER_ID, candId)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_SLUG, candSlug)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_TITLE, candTitle)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_AUTHOR, candAuthor)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CONFIDENCE, conf)
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.STATUS, "PENDING")
                            .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CREATED_AT, now)
                            .onConflict(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.WORK_ID, HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_HARDCOVER_ID)
                            .doNothing()
                            .execute();
                }
            } catch (Exception e) {
                log.debug("Hardcover auto-fetch failed for '{}': {}", w.getTitle(), e.getMessage());
            }
        }
        return listMatchesOn(writeDsl, principal, "PENDING");
    }

    public List<MatchCandidateView> listMatches(YolkPrincipal principal, String status) {
        assertAllowed(principal);
        return listMatchesOn(readDsl, principal, status);
    }

    private List<MatchCandidateView> listMatchesOn(DSLContext dsl, YolkPrincipal principal, String status) {
        var q = dsl.select(
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.ID,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.WORK_ID,
                        Works.WORKS.TITLE,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_HARDCOVER_ID,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_SLUG,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_TITLE,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CANDIDATE_AUTHOR,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CONFIDENCE,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.STATUS,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CREATED_AT,
                        HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.REVIEWED_AT)
                .from(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.WORK_ID))
                .where(securityScope.visibleWorksCondition(principal));
        if (status != null && !status.isBlank()) {
            q = q.and(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.STATUS.eq(status.toUpperCase(Locale.ROOT)));
        }
        return q.orderBy(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CONFIDENCE.desc(), HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.CREATED_AT.desc())
                .limit(100)
                .fetch(r -> new MatchCandidateView(
                        r.value1(), r.value2(), r.value3(), r.value4(), r.value5(),
                        r.value6(), r.value7(), r.value8(), r.value9(), r.value10(), r.value11()
                ));
    }

    @Transactional
    public MatchCandidateView reviewMatch(YolkPrincipal principal, String matchId, boolean approve) {
        assertAllowed(principal);
        HardcoverMatchQueueRecord rec = writeDsl.selectFrom(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE)
                .where(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.ID.eq(matchId)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Match candidate not found");
        WorksRecord work = requireVisibleWork(principal, rec.getWorkId());
        String now = Instant.now().toString();
        String newStatus = approve ? "APPROVED" : "REJECTED";

        writeDsl.update(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE)
                .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.STATUS, newStatus)
                .set(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.REVIEWED_AT, now)
                .where(HardcoverMatchQueue.HARDCOVER_MATCH_QUEUE.ID.eq(matchId))
                .execute();

        if (approve) {
            writeDsl.deleteFrom(WorkIdentifiers.WORK_IDENTIFIERS)
                    .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(rec.getWorkId()))
                    .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("hardcover", "hardcover_id"))
                    .execute();
            writeDsl.insertInto(WorkIdentifiers.WORK_IDENTIFIERS)
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.ID, UUID.randomUUID().toString())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID, rec.getWorkId())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE, "hardcover_id")
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID, rec.getCandidateHardcoverId())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.CREATED_AT, now)
                    .execute();
        }
        return new MatchCandidateView(
                rec.getId(), rec.getWorkId(), work.getTitle(), rec.getCandidateHardcoverId(),
                rec.getCandidateSlug(), rec.getCandidateTitle(), rec.getCandidateAuthor(),
                rec.getConfidence(), newStatus, rec.getCreatedAt(), now
        );
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private JsonNode executeGraphQl(String token, String query, Map<String, Object> variables) throws Exception {
        String endpoint = settingsRegistry.getString("hardcover.api_url");
        if (endpoint == null || endpoint.isBlank()) endpoint = "https://api.hardcover.app/v1/graphql";
        URI uri = URI.create(endpoint.trim());
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);

        String authHeader = token.startsWith("Bearer ") ? token : "Bearer " + token;
        String raw = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authHeader)
                .body(Map.of("query", query, "variables", variables))
                .retrieve()
                .body(String.class);
        return objectMapper.readTree(raw == null ? "{}" : raw);
    }

    private String findHardcoverId(String workId) {
        return findHardcoverIdOn(readDsl, workId);
    }

    private String findHardcoverIdOn(DSLContext dsl, String workId) {
        return dsl.select(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID)
                .from(WorkIdentifiers.WORK_IDENTIFIERS)
                .where(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID.eq(workId))
                .and(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE.in("hardcover_id", "hardcover"))
                .limit(1)
                .fetchOneInto(String.class);
    }

    private WorksRecord requireVisibleWork(YolkPrincipal principal, String workId) {
        WorksRecord w = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal))).fetchOne();
        if (w == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        return w;
    }

    private void assertAllowed(YolkPrincipal principal) {
        if (principal.isRequesterOnly()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requester accounts cannot use Hardcover Sync");
        }
    }

    private static int mapReadStatusToHardcoverId(String status) {
        if (status == null) return 1;
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "READ" -> 3;
            case "READING" -> 2;
            case "DNF", "ABANDONED" -> 5;
            default -> 1;
        };
    }

    private static Object parseIntOrString(String id) {
        try { return Integer.parseInt(id.trim()); } catch (NumberFormatException e) { return id.trim(); }
    }

    private static String buildJournalEntry(NotebookEntriesRecord e) {
        StringBuilder sb = new StringBuilder();
        if (e.getSelectedText() != null && !e.getSelectedText().isBlank()) {
            sb.append("\"").append(e.getSelectedText().trim()).append("\"");
        }
        if (e.getNoteContent() != null && !e.getNoteContent().isBlank()) {
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(e.getNoteContent().trim());
        }
        return sb.toString();
    }

    private HardcoverSettingsView toView(HardcoverUserSettingsRecord r) {
        return new HardcoverSettingsView(
                r.getApiTokenEnc() != null && !r.getApiTokenEnc().isBlank(),
                r.getSyncProgress() == 1,
                r.getSyncAnnotations() == 1,
                r.getAutoFetchIds() == 1,
                r.getLastSyncedAt(),
                r.getLastError()
        );
    }
}
