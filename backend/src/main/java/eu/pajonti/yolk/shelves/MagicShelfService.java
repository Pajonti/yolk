package eu.pajonti.yolk.shelves;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.HiddenMagicShelfTemplates;
import eu.pajonti.yolk.jooq.tables.MagicShelfCache;
import eu.pajonti.yolk.jooq.tables.MagicShelves;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.MagicShelfCacheRecord;
import eu.pajonti.yolk.jooq.tables.records.MagicShelvesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class MagicShelfService {

    public record MagicShelfView(
            String id,
            String userId,
            String name,
            String description,
            String icon,
            boolean isPublic,
            boolean isSystem,
            String templateKey,
            String filterJson,
            boolean koboSync,
            boolean opdsExposed,
            int bookCount
    ) {}

    public record UpsertMagicShelfInput(
            String name,
            String description,
            String icon,
            Boolean isPublic,
            String filterJson,
            Boolean koboSync,
            Boolean opdsExposed
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final MagicShelfRuleCompiler compiler;
    private final CatalogSecurityScope securityScope;
    private final CatalogService catalogService;
    private final ObjectMapper objectMapper;

    public MagicShelfService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            MagicShelfRuleCompiler compiler,
            CatalogSecurityScope securityScope,
            CatalogService catalogService,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.compiler = compiler;
        this.securityScope = securityScope;
        this.catalogService = catalogService;
        this.objectMapper = objectMapper;
    }

    public List<MagicShelfView> listVisible(YolkPrincipal principal) {
        Set<String> hidden = readDsl.select(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.TEMPLATE_KEY)
                .from(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES)
                .where(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.USER_ID.eq(principal.userId()))
                .fetchSet(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.TEMPLATE_KEY);

        List<MagicShelvesRecord> rows = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1)
                        .or(MagicShelves.MAGIC_SHELVES.IS_PUBLIC.eq(1))
                        .or(MagicShelves.MAGIC_SHELVES.USER_ID.eq(principal.userId())))
                .orderBy(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.desc(), MagicShelves.MAGIC_SHELVES.NAME.asc())
                .fetch();

        return rows.stream()
                .filter(r -> r.getTemplateKey() == null || !hidden.contains(r.getTemplateKey()))
                .map(r -> toViewOn(readDsl, principal, r))
                .toList();
    }

    @Transactional
    public MagicShelfView create(YolkPrincipal principal, UpsertMagicShelfInput input) {
        if (input == null || input.name() == null || input.name().isBlank() || input.filterJson() == null) {
            throw new IllegalArgumentException("Magic Shelf name and filterJson are required");
        }
        // Validate AST compiles cleanly before persisting
        compiler.compileJson(input.filterJson(), principal.userId());

        boolean isPub = Boolean.TRUE.equals(input.isPublic());
        if (isPub && !principal.has(Permission.CAN_MANAGE_PUBLIC_SHELVES)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_MANAGE_PUBLIC_SHELVES permission");
        }
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(MagicShelves.MAGIC_SHELVES)
                .set(MagicShelves.MAGIC_SHELVES.ID, id)
                .set(MagicShelves.MAGIC_SHELVES.USER_ID, principal.userId())
                .set(MagicShelves.MAGIC_SHELVES.NAME, input.name().trim())
                .set(MagicShelves.MAGIC_SHELVES.DESCRIPTION, input.description())
                .set(MagicShelves.MAGIC_SHELVES.ICON, input.icon() == null || input.icon().isBlank() ? "sparkles" : input.icon().trim())
                .set(MagicShelves.MAGIC_SHELVES.IS_PUBLIC, isPub ? 1 : 0)
                .set(MagicShelves.MAGIC_SHELVES.IS_SYSTEM, 0)
                .set(MagicShelves.MAGIC_SHELVES.FILTER_JSON, input.filterJson())
                .set(MagicShelves.MAGIC_SHELVES.KOBO_SYNC, Boolean.TRUE.equals(input.koboSync()) ? 1 : 0)
                .set(MagicShelves.MAGIC_SHELVES.OPDS_EXPOSED, input.opdsExposed() == null || input.opdsExposed() ? 1 : 0)
                .set(MagicShelves.MAGIC_SHELVES.CREATED_AT, now)
                .set(MagicShelves.MAGIC_SHELVES.UPDATED_AT, now)
                .execute();

        MagicShelvesRecord rec = writeDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).fetchOne();
        return toViewOn(writeDsl, principal, rec);
    }

    @Transactional
    public MagicShelfView update(YolkPrincipal principal, String id, UpsertMagicShelfInput input) {
        MagicShelvesRecord rec = writeDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Magic Shelf not found");
        if (rec.getIsSystem() == 1 || (!principal.userId().equals(rec.getUserId()) && !principal.isAdmin())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot modify this Magic Shelf");
        }
        if (input.filterJson() != null) {
            compiler.compileJson(input.filterJson(), principal.userId());
        }
        var upd = writeDsl.update(MagicShelves.MAGIC_SHELVES).set(MagicShelves.MAGIC_SHELVES.UPDATED_AT, Instant.now().toString());
        if (input.name() != null && !input.name().isBlank()) upd = upd.set(MagicShelves.MAGIC_SHELVES.NAME, input.name().trim());
        if (input.description() != null) upd = upd.set(MagicShelves.MAGIC_SHELVES.DESCRIPTION, input.description());
        if (input.icon() != null && !input.icon().isBlank()) upd = upd.set(MagicShelves.MAGIC_SHELVES.ICON, input.icon().trim());
        if (input.filterJson() != null) upd = upd.set(MagicShelves.MAGIC_SHELVES.FILTER_JSON, input.filterJson());
        if (input.isPublic() != null) upd = upd.set(MagicShelves.MAGIC_SHELVES.IS_PUBLIC, input.isPublic() ? 1 : 0);
        if (input.koboSync() != null) upd = upd.set(MagicShelves.MAGIC_SHELVES.KOBO_SYNC, input.koboSync() ? 1 : 0);
        if (input.opdsExposed() != null) upd = upd.set(MagicShelves.MAGIC_SHELVES.OPDS_EXPOSED, input.opdsExposed() ? 1 : 0);
        upd.where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).execute();

        writeDsl.deleteFrom(MagicShelfCache.MAGIC_SHELF_CACHE).where(MagicShelfCache.MAGIC_SHELF_CACHE.SHELF_ID.eq(id)).execute();
        return toViewOn(writeDsl, principal, writeDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void delete(YolkPrincipal principal, String id) {
        MagicShelvesRecord rec = writeDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Magic Shelf not found");
        if (rec.getIsSystem() == 1) {
            hideSystemTemplate(principal, rec.getTemplateKey(), true);
            return;
        }
        if (!principal.userId().equals(rec.getUserId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot delete this Magic Shelf");
        }
        writeDsl.deleteFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(id)).execute();
    }

    @Transactional
    public void hideSystemTemplate(YolkPrincipal principal, String templateKey, boolean hidden) {
        if (hidden) {
            writeDsl.insertInto(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES)
                    .set(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.USER_ID, principal.userId())
                    .set(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.TEMPLATE_KEY, templateKey)
                    .set(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.HIDDEN_AT, Instant.now().toString())
                    .onConflictDoNothing()
                    .execute();
        } else {
            writeDsl.deleteFrom(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES)
                    .where(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.USER_ID.eq(principal.userId())
                            .and(HiddenMagicShelfTemplates.HIDDEN_MAGIC_SHELF_TEMPLATES.TEMPLATE_KEY.eq(templateKey)))
                    .execute();
        }
    }

    public List<String> evaluateWorkIds(YolkPrincipal principal, String shelfId) {
        MagicShelvesRecord rec = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(shelfId)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Magic Shelf not found");
        return resolveCachedWorkIdsOn(readDsl, principal, rec);
    }

    public List<CatalogService.WorkCardView> evaluateMagicShelf(YolkPrincipal principal, String shelfId, int limit) {
        MagicShelvesRecord rec = readDsl.selectFrom(MagicShelves.MAGIC_SHELVES).where(MagicShelves.MAGIC_SHELVES.ID.eq(shelfId)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Magic Shelf not found");
        List<String> ids = resolveCachedWorkIdsOn(readDsl, principal, rec);
        if (ids.isEmpty()) return List.of();
        List<String> slice = ids.subList(0, Math.min(ids.size(), Math.clamp(limit <= 0 ? 60 : limit, 1, 200)));
        List<WorksRecord> rows = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.in(slice))
                .orderBy(Works.WORKS.ADDED_AT.desc())
                .fetch();
        return catalogService.toCardViews(rows, principal.userId());
    }

    public Map<String, Object> previewRule(YolkPrincipal principal, String filterJson, int limit) {
        Condition ruleCond = compiler.compileJson(filterJson, principal.userId());
        Condition full = securityScope.visibleWorksCondition(principal).and(ruleCond);
        Long count = readDsl.selectCount().from(Works.WORKS).where(full).fetchOne(0, Long.class);
        List<WorksRecord> sample = readDsl.selectFrom(Works.WORKS)
                .where(full)
                .orderBy(Works.WORKS.ADDED_AT.desc())
                .limit(Math.clamp(limit <= 0 ? 12 : limit, 1, 50))
                .fetch();
        return Map.of(
                "totalCount", count == null ? 0L : count,
                "items", catalogService.toCardViews(sample, principal.userId())
        );
    }

    private List<String> resolveCachedWorkIdsOn(DSLContext queryDsl, YolkPrincipal principal, MagicShelvesRecord shelf) {
        String todayUtc = LocalDate.now(ZoneOffset.UTC).toString();
        MagicShelfCacheRecord cached = queryDsl.selectFrom(MagicShelfCache.MAGIC_SHELF_CACHE)
                .where(MagicShelfCache.MAGIC_SHELF_CACHE.SHELF_ID.eq(shelf.getId())
                        .and(MagicShelfCache.MAGIC_SHELF_CACHE.USER_ID.eq(principal.userId())))
                .fetchOne();
        if (cached != null && todayUtc.equals(cached.getComputedDateUtc())) {
            return readStringList(cached.getWorkIdsJson());
        }

        Condition ruleCond = compiler.compileJson(shelf.getFilterJson(), principal.userId());
        Condition full = securityScope.visibleWorksCondition(principal).and(ruleCond);
        List<String> ids = queryDsl.select(Works.WORKS.ID)
                .from(Works.WORKS)
                .where(full)
                .orderBy(Works.WORKS.ADDED_AT.desc(), Works.WORKS.ID.desc())
                .limit(1000)
                .fetchInto(String.class);

        String now = Instant.now().toString();
        String json = writeJson(ids);
        writeDsl.insertInto(MagicShelfCache.MAGIC_SHELF_CACHE)
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.SHELF_ID, shelf.getId())
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.USER_ID, principal.userId())
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.WORK_IDS_JSON, json)
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.BOOK_COUNT, ids.size())
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.COMPUTED_DATE_UTC, todayUtc)
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.UPDATED_AT, now)
                .onConflict(MagicShelfCache.MAGIC_SHELF_CACHE.SHELF_ID, MagicShelfCache.MAGIC_SHELF_CACHE.USER_ID)
                .doUpdate()
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.WORK_IDS_JSON, json)
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.BOOK_COUNT, ids.size())
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.COMPUTED_DATE_UTC, todayUtc)
                .set(MagicShelfCache.MAGIC_SHELF_CACHE.UPDATED_AT, now)
                .execute();
        return ids;
    }

    private MagicShelfView toViewOn(DSLContext queryDsl, YolkPrincipal principal, MagicShelvesRecord r) {
        int count = resolveCachedWorkIdsOn(queryDsl, principal, r).size();
        return new MagicShelfView(
                r.getId(), r.getUserId(), r.getName(), r.getDescription(), r.getIcon(),
                r.getIsPublic() == 1, r.getIsSystem() == 1, r.getTemplateKey(),
                r.getFilterJson(), r.getKoboSync() == 1, r.getOpdsExposed() == 1, count
        );
    }

    private List<String> readStringList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
