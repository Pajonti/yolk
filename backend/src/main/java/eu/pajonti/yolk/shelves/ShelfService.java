package eu.pajonti.yolk.shelves;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.ShelfArchives;
import eu.pajonti.yolk.jooq.tables.ShelfItems;
import eu.pajonti.yolk.jooq.tables.Shelves;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.ShelvesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class ShelfService {

    public record ShelfView(
            String id,
            String userId,
            String name,
            String description,
            String icon,
            boolean isPublic,
            boolean koboSync,
            boolean opdsExposed,
            long bookCount,
            String createdAt
    ) {}

    public record UpsertShelfInput(
            String name,
            String description,
            String icon,
            Boolean isPublic,
            Boolean koboSync,
            Boolean opdsExposed
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;
    private final CatalogService catalogService;

    public ShelfService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogSecurityScope securityScope,
            CatalogService catalogService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.securityScope = securityScope;
        this.catalogService = catalogService;
    }

    public List<ShelfView> listAccessible(YolkPrincipal principal) {
        return readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .fetch(r -> toView(readDsl, r));
    }

    @Transactional
    public ShelfView create(YolkPrincipal principal, UpsertShelfInput input) {
        if (input == null || input.name() == null || input.name().isBlank()) {
            throw new IllegalArgumentException("Shelf name is required");
        }
        boolean isPub = Boolean.TRUE.equals(input.isPublic());
        if (isPub && !principal.has(Permission.CAN_MANAGE_PUBLIC_SHELVES)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_MANAGE_PUBLIC_SHELVES permission");
        }
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Shelves.SHELVES)
                .set(Shelves.SHELVES.ID, id)
                .set(Shelves.SHELVES.UUID, UUID.randomUUID().toString())
                .set(Shelves.SHELVES.USER_ID, principal.userId())
                .set(Shelves.SHELVES.NAME, input.name().trim())
                .set(Shelves.SHELVES.DESCRIPTION, input.description())
                .set(Shelves.SHELVES.ICON, input.icon() == null || input.icon().isBlank() ? "bookmark" : input.icon().trim())
                .set(Shelves.SHELVES.IS_PUBLIC, isPub ? 1 : 0)
                .set(Shelves.SHELVES.KOBO_SYNC, Boolean.TRUE.equals(input.koboSync()) ? 1 : 0)
                .set(Shelves.SHELVES.OPDS_EXPOSED, input.opdsExposed() == null || input.opdsExposed() ? 1 : 0)
                .set(Shelves.SHELVES.CREATED_AT, now)
                .set(Shelves.SHELVES.UPDATED_AT, now)
                .execute();
        return toView(writeDsl, writeDsl.selectFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public ShelfView update(YolkPrincipal principal, String id, UpsertShelfInput input) {
        ShelvesRecord rec = requireWritableShelf(principal, id);
        var upd = writeDsl.update(Shelves.SHELVES).set(Shelves.SHELVES.UPDATED_AT, Instant.now().toString());
        if (input.name() != null && !input.name().isBlank()) upd = upd.set(Shelves.SHELVES.NAME, input.name().trim());
        if (input.description() != null) upd = upd.set(Shelves.SHELVES.DESCRIPTION, input.description());
        if (input.icon() != null && !input.icon().isBlank()) upd = upd.set(Shelves.SHELVES.ICON, input.icon().trim());
        if (input.isPublic() != null) {
            if (input.isPublic() && !principal.has(Permission.CAN_MANAGE_PUBLIC_SHELVES)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_MANAGE_PUBLIC_SHELVES permission");
            }
            upd = upd.set(Shelves.SHELVES.IS_PUBLIC, input.isPublic() ? 1 : 0);
        }
        if (input.koboSync() != null) upd = upd.set(Shelves.SHELVES.KOBO_SYNC, input.koboSync() ? 1 : 0);
        if (input.opdsExposed() != null) upd = upd.set(Shelves.SHELVES.OPDS_EXPOSED, input.opdsExposed() ? 1 : 0);
        upd.where(Shelves.SHELVES.ID.eq(rec.getId())).execute();
        return toView(writeDsl, writeDsl.selectFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void delete(YolkPrincipal principal, String id) {
        requireWritableShelf(principal, id);
        writeDsl.deleteFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(id)).execute();
    }

    public List<CatalogService.WorkCardView> listShelfWorks(YolkPrincipal principal, String shelfId) {
        ShelvesRecord rec = readDsl.selectFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(shelfId)).fetchOne();
        if (rec == null || (rec.getIsPublic() == 0 && !rec.getUserId().equals(principal.userId()) && !principal.isAdmin())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shelf not found");
        }
        List<WorksRecord> rows = readDsl.select(Works.WORKS.fields())
                .from(Works.WORKS)
                .join(ShelfItems.SHELF_ITEMS).on(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID))
                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId).and(securityScope.visibleWorksCondition(principal)))
                .orderBy(ShelfItems.SHELF_ITEMS.SORT_ORDER.asc(), ShelfItems.SHELF_ITEMS.ADDED_AT.desc())
                .fetchInto(WorksRecord.class);
        return catalogService.toCardViews(rows, principal.userId());
    }

    @Transactional
    public void addWork(YolkPrincipal principal, String shelfId, String workId) {
        requireWritableShelf(principal, shelfId);
        Integer maxOrd = writeDsl.select(org.jooq.impl.DSL.max(ShelfItems.SHELF_ITEMS.SORT_ORDER))
                .from(ShelfItems.SHELF_ITEMS)
                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId))
                .fetchOne(0, Integer.class);
        writeDsl.insertInto(ShelfItems.SHELF_ITEMS)
                .set(ShelfItems.SHELF_ITEMS.SHELF_ID, shelfId)
                .set(ShelfItems.SHELF_ITEMS.WORK_ID, workId)
                .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, maxOrd == null ? 0 : maxOrd + 1)
                .set(ShelfItems.SHELF_ITEMS.ADDED_AT, Instant.now().toString())
                .onConflictDoNothing()
                .execute();
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
    }

    @Transactional
    public void removeWork(YolkPrincipal principal, String shelfId, String workId) {
        ShelvesRecord shelf = requireWritableShelf(principal, shelfId);
        int deleted = writeDsl.deleteFrom(ShelfItems.SHELF_ITEMS)
                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(workId)))
                .execute();
        if (deleted > 0 && shelf.getKoboSync() == 1) {
            writeDsl.insertInto(ShelfArchives.SHELF_ARCHIVES)
                    .set(ShelfArchives.SHELF_ARCHIVES.ID, UUID.randomUUID().toString())
                    .set(ShelfArchives.SHELF_ARCHIVES.USER_ID, shelf.getUserId())
                    .set(ShelfArchives.SHELF_ARCHIVES.SHELF_ID, shelfId)
                    .set(ShelfArchives.SHELF_ARCHIVES.WORK_ID, workId)
                    .set(ShelfArchives.SHELF_ARCHIVES.ARCHIVED_AT, Instant.now().toString())
                    .execute();
        }
        catalogService.invalidateMagicShelfCachesOn(writeDsl);
    }

    @Transactional
    public void reorderWorks(YolkPrincipal principal, String shelfId, List<String> orderedWorkIds) {
        requireWritableShelf(principal, shelfId);
        if (orderedWorkIds == null) return;
        for (int i = 0; i < orderedWorkIds.size(); i++) {
            writeDsl.update(ShelfItems.SHELF_ITEMS)
                    .set(ShelfItems.SHELF_ITEMS.SORT_ORDER, i)
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId)
                            .and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(orderedWorkIds.get(i))))
                    .execute();
        }
    }

    private ShelvesRecord requireWritableShelf(YolkPrincipal principal, String shelfId) {
        ShelvesRecord rec = writeDsl.selectFrom(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(shelfId)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shelf not found");
        if (!rec.getUserId().equals(principal.userId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not allowed to edit this shelf");
        }
        return rec;
    }

    private ShelfView toView(DSLContext dsl, ShelvesRecord r) {
        Long count = dsl.selectCount().from(ShelfItems.SHELF_ITEMS)
                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(r.getId())).fetchOne(0, Long.class);
        return new ShelfView(
                r.getId(), r.getUserId(), r.getName(), r.getDescription(), r.getIcon(),
                r.getIsPublic() == 1, r.getKoboSync() == 1, r.getOpdsExposed() == 1,
                count == null ? 0L : count, r.getCreatedAt()
        );
    }
}
