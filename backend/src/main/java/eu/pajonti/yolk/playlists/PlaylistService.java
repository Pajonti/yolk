package eu.pajonti.yolk.playlists;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.PlaylistItemsRecord;
import eu.pajonti.yolk.jooq.tables.records.PlaylistsRecord;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

/**
 * Polymorphic private audio playlists mixing audiobooks (WORK) and podcast episodes (PODCAST_EPISODE),
 * with manual reordering, batch add/remove, resolved playback queue payloads and 1-click Shelf -> Playlist conversion.
 */
@Service
public class PlaylistService {

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final CatalogSecurityScope securityScope;
    private final AuditService auditService;

    public PlaylistService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            CatalogSecurityScope securityScope,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.securityScope = securityScope;
        this.auditService = auditService;
    }

    public record PlaylistItemRef(String itemType, String itemId) {}

    public record ResolvedPlaylistItemView(
            String id,
            String itemType, // WORK | PODCAST_EPISODE
            String itemId,
            String podcastId,
            int sortOrder,
            String title,
            String subtitle,
            String coverUrl,
            double durationSeconds,
            double currentTimeSeconds,
            double progressPercent,
            boolean isFinished,
            boolean playable,
            String addedAt
    ) {}

    public record PlaylistView(
            String id,
            String userId,
            String libraryId,
            String name,
            String description,
            int itemCount,
            double totalDurationSeconds,
            List<ResolvedPlaylistItemView> items,
            String createdAt,
            String updatedAt
    ) {}

    public record CreatePlaylistRequest(
            String name,
            String description,
            String libraryId,
            List<PlaylistItemRef> items
    ) {}

    public record UpdatePlaylistRequest(
            String name,
            String description
    ) {}

    public record ReorderRequest(List<String> playlistItemIds) {}

    public List<PlaylistView> listPlaylists(YolkPrincipal principal, String libraryId) {
        org.jooq.Condition cond = Playlists.PLAYLISTS.USER_ID.eq(principal.userId());
        if (libraryId != null && !libraryId.isBlank()) {
            cond = cond.and(Playlists.PLAYLISTS.LIBRARY_ID.eq(libraryId));
        }
        List<PlaylistsRecord> rows = readDsl.selectFrom(Playlists.PLAYLISTS)
                .where(cond)
                .orderBy(Playlists.PLAYLISTS.UPDATED_AT.desc(), Playlists.PLAYLISTS.NAME.asc())
                .fetch();
        return rows.stream().map(r -> buildPlaylistView(principal, r)).toList();
    }

    public PlaylistView getPlaylist(YolkPrincipal principal, String playlistId) {
        PlaylistsRecord rec = requireOwnedPlaylist(principal, playlistId);
        return buildPlaylistView(principal, rec);
    }

    @Transactional
    public PlaylistView createPlaylist(YolkPrincipal principal, CreatePlaylistRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Playlist name is required");
        }
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(Playlists.PLAYLISTS)
                .set(Playlists.PLAYLISTS.ID, id)
                .set(Playlists.PLAYLISTS.USER_ID, principal.userId())
                .set(Playlists.PLAYLISTS.LIBRARY_ID, req.libraryId())
                .set(Playlists.PLAYLISTS.NAME, req.name().trim())
                .set(Playlists.PLAYLISTS.DESCRIPTION, req.description())
                .set(Playlists.PLAYLISTS.CREATED_AT, now)
                .set(Playlists.PLAYLISTS.UPDATED_AT, now)
                .execute();

        if (req.items() != null && !req.items().isEmpty()) {
            addItemsInternal(principal, id, req.items(), now);
        }

        auditService.record(AuditAction.PLAYLIST_CREATED, "INFO", principal, "PLAYLIST", id, null, null,
                Map.of("name", req.name().trim()));
        return buildPlaylistView(principal, writeDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public PlaylistView updatePlaylist(YolkPrincipal principal, String playlistId, UpdatePlaylistRequest req) {
        requireOwnedPlaylist(principal, playlistId);
        String now = Instant.now().toString();
        var upd = writeDsl.update(Playlists.PLAYLISTS).set(Playlists.PLAYLISTS.UPDATED_AT, now);
        if (req.name() != null && !req.name().isBlank()) {
            upd = upd.set(Playlists.PLAYLISTS.NAME, req.name().trim());
        }
        if (req.description() != null) {
            upd = upd.set(Playlists.PLAYLISTS.DESCRIPTION, req.description());
        }
        upd.where(Playlists.PLAYLISTS.ID.eq(playlistId)).execute();
        return buildPlaylistView(principal, writeDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).fetchOne());
    }

    @Transactional
    public void deletePlaylist(YolkPrincipal principal, String playlistId) {
        requireOwnedPlaylist(principal, playlistId);
        writeDsl.deleteFrom(Playlists.PLAYLISTS).where(Playlists.PLAYLISTS.ID.eq(playlistId)).execute();
    }

    @Transactional
    public PlaylistView addItems(YolkPrincipal principal, String playlistId, List<PlaylistItemRef> items) {
        requireOwnedPlaylist(principal, playlistId);
        String now = Instant.now().toString();
        addItemsInternal(principal, playlistId, items, now);
        writeDsl.update(Playlists.PLAYLISTS)
                .set(Playlists.PLAYLISTS.UPDATED_AT, now)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).execute();
        return buildPlaylistView(principal, writeDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).fetchOne());
    }

    @Transactional
    public PlaylistView removeItems(YolkPrincipal principal, String playlistId, List<PlaylistItemRef> items) {
        requireOwnedPlaylist(principal, playlistId);
        if (items != null) {
            for (var ref : items) {
                if (ref.itemType() == null || ref.itemId() == null) continue;
                writeDsl.deleteFrom(PlaylistItems.PLAYLIST_ITEMS)
                        .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(playlistId))
                        .and(PlaylistItems.PLAYLIST_ITEMS.ITEM_TYPE.eq(ref.itemType().trim().toUpperCase(Locale.ROOT)))
                        .and(PlaylistItems.PLAYLIST_ITEMS.ITEM_ID.eq(ref.itemId().trim()))
                        .execute();
            }
        }
        compactSortOrder(playlistId);
        writeDsl.update(Playlists.PLAYLISTS)
                .set(Playlists.PLAYLISTS.UPDATED_AT, Instant.now().toString())
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).execute();
        return buildPlaylistView(principal, writeDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).fetchOne());
    }

    @Transactional
    public PlaylistView reorderItems(YolkPrincipal principal, String playlistId, List<String> playlistItemIds) {
        requireOwnedPlaylist(principal, playlistId);
        if (playlistItemIds != null) {
            for (int i = 0; i < playlistItemIds.size(); i++) {
                writeDsl.update(PlaylistItems.PLAYLIST_ITEMS)
                        .set(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER, i)
                        .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(playlistId))
                        .and(PlaylistItems.PLAYLIST_ITEMS.ID.eq(playlistItemIds.get(i)))
                        .execute();
            }
        }
        writeDsl.update(Playlists.PLAYLISTS)
                .set(Playlists.PLAYLISTS.UPDATED_AT, Instant.now().toString())
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).execute();
        return buildPlaylistView(principal, writeDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId)).fetchOne());
    }

    @Transactional
    public PlaylistView createFromShelf(YolkPrincipal principal, String shelfId, String customName) {
        var shelf = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.ID.eq(shelfId))
                .and(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .fetchOne();
        if (shelf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shelf not found");
        }

        // Collect all visible works on this shelf that carry an AUDIOBOOK media file, preserving shelf order
        List<String> audioWorkIds = readDsl.select(ShelfItems.SHELF_ITEMS.WORK_ID)
                .from(ShelfItems.SHELF_ITEMS)
                .join(Works.WORKS).on(Works.WORKS.ID.eq(ShelfItems.SHELF_ITEMS.WORK_ID))
                .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId))
                .and(securityScope.visibleWorksCondition(principal))
                .andExists(readDsl.selectOne().from(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(Works.WORKS.ID))
                        .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                        .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(ShelfItems.SHELF_ITEMS.SORT_ORDER.asc(), ShelfItems.SHELF_ITEMS.ADDED_AT.asc())
                .fetchInto(String.class);

        String name = (customName != null && !customName.isBlank()) ? customName.trim() : shelf.getName();
        List<PlaylistItemRef> refs = audioWorkIds.stream().map(w -> new PlaylistItemRef("WORK", w)).toList();
        return createPlaylist(principal, new CreatePlaylistRequest(name, shelf.getDescription(), null, refs));
    }

    // ---- Helpers ----

    private void addItemsInternal(YolkPrincipal principal, String playlistId, List<PlaylistItemRef> items, String now) {
        Integer maxOrder = writeDsl.select(org.jooq.impl.DSL.max(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER))
                .from(PlaylistItems.PLAYLIST_ITEMS)
                .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(playlistId))
                .fetchOne(0, Integer.class);
        int cursor = maxOrder == null ? 0 : maxOrder + 1;

        for (var ref : items) {
            if (ref == null || ref.itemType() == null || ref.itemId() == null || ref.itemId().isBlank()) continue;
            String type = ref.itemType().trim().toUpperCase(Locale.ROOT);
            String targetId = ref.itemId().trim();
            if ("WORK".equals(type)) {
                boolean visible = readDsl.fetchExists(
                        readDsl.selectOne().from(Works.WORKS)
                                .where(Works.WORKS.ID.eq(targetId).and(securityScope.visibleWorksCondition(principal)))
                );
                if (!visible) continue;
            } else if ("PODCAST_EPISODE".equals(type)) {
                boolean exists = readDsl.fetchExists(
                        readDsl.selectOne().from(PodcastEpisodes.PODCAST_EPISODES)
                                .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(targetId))
                );
                if (!exists) continue;
            } else {
                continue;
            }

            int inserted = writeDsl.insertInto(PlaylistItems.PLAYLIST_ITEMS)
                    .set(PlaylistItems.PLAYLIST_ITEMS.ID, UUID.randomUUID().toString())
                    .set(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID, playlistId)
                    .set(PlaylistItems.PLAYLIST_ITEMS.ITEM_TYPE, type)
                    .set(PlaylistItems.PLAYLIST_ITEMS.ITEM_ID, targetId)
                    .set(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER, cursor)
                    .set(PlaylistItems.PLAYLIST_ITEMS.ADDED_AT, now)
                    .onConflictDoNothing()
                    .execute();
            if (inserted > 0) cursor++;
        }
    }

    private void compactSortOrder(String playlistId) {
        List<String> ids = writeDsl.select(PlaylistItems.PLAYLIST_ITEMS.ID)
                .from(PlaylistItems.PLAYLIST_ITEMS)
                .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(playlistId))
                .orderBy(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER.asc(), PlaylistItems.PLAYLIST_ITEMS.ADDED_AT.asc())
                .fetchInto(String.class);
        for (int i = 0; i < ids.size(); i++) {
            writeDsl.update(PlaylistItems.PLAYLIST_ITEMS)
                    .set(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER, i)
                    .where(PlaylistItems.PLAYLIST_ITEMS.ID.eq(ids.get(i)))
                    .execute();
        }
    }

    private PlaylistsRecord requireOwnedPlaylist(YolkPrincipal principal, String playlistId) {
        PlaylistsRecord rec = readDsl.selectFrom(Playlists.PLAYLISTS)
                .where(Playlists.PLAYLISTS.ID.eq(playlistId))
                .and(Playlists.PLAYLISTS.USER_ID.eq(principal.userId()))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Playlist not found");
        }
        return rec;
    }

    private PlaylistView buildPlaylistView(YolkPrincipal principal, PlaylistsRecord rec) {
        // Use writeDsl inside build when called right after mutation to respect read-your-own-writes!
        List<PlaylistItemsRecord> rows = writeDsl.selectFrom(PlaylistItems.PLAYLIST_ITEMS)
                .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(rec.getId()))
                .orderBy(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER.asc(), PlaylistItems.PLAYLIST_ITEMS.ADDED_AT.asc())
                .fetch();

        List<ResolvedPlaylistItemView> resolved = new ArrayList<>();
        double totalDuration = 0.0;

        for (var item : rows) {
            if ("WORK".equals(item.getItemType())) {
                var work = readDsl.selectFrom(Works.WORKS)
                        .where(Works.WORKS.ID.eq(item.getItemId()).and(securityScope.visibleWorksCondition(principal)))
                        .fetchOne();
                if (work == null) continue;
                var mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()))
                        .and(MediaFiles.MEDIA_FILES.SLOT.eq("AUDIOBOOK"))
                        .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                        .limit(1).fetchOne();
                double dur = mf != null && mf.getDurationSeconds() != null ? mf.getDurationSeconds() : 0.0;
                double curTime = 0.0;
                double pct = 0.0;
                boolean fin = false;
                if (mf != null) {
                    var fp = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                            .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                            .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                            .fetchOne();
                    if (fp != null) {
                        curTime = fp.getCurrentTimeSeconds() == null ? 0.0 : fp.getCurrentTimeSeconds();
                        pct = fp.getProgressPercent() == null ? 0.0 : fp.getProgressPercent();
                        fin = pct >= 98.5;
                    }
                }
                totalDuration += dur;
                resolved.add(new ResolvedPlaylistItemView(
                        item.getId(), "WORK", work.getId(), null, item.getSortOrder(),
                        work.getTitle(), work.getFtsAuthorsText(),
                        "/api/v1/covers/" + work.getId() + "?slot=audio",
                        dur, curTime, pct, fin, mf != null, item.getAddedAt()
                ));
            } else if ("PODCAST_EPISODE".equals(item.getItemType())) {
                var ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                        .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(item.getItemId())).fetchOne();
                if (ep == null) continue;
                var pod = readDsl.selectFrom(Podcasts.PODCASTS)
                        .where(Podcasts.PODCASTS.ID.eq(ep.getPodcastId())).fetchOne();
                var pr = readDsl.selectFrom(UserEpisodeProgress.USER_EPISODE_PROGRESS)
                        .where(UserEpisodeProgress.USER_EPISODE_PROGRESS.USER_ID.eq(principal.userId()))
                        .and(UserEpisodeProgress.USER_EPISODE_PROGRESS.PODCAST_EPISODE_ID.eq(ep.getId()))
                        .fetchOne();
                double dur = ep.getDurationSeconds() == null ? 0.0 : ep.getDurationSeconds();
                double curTime = pr != null ? pr.getCurrentTimeSeconds() : 0.0;
                double pct = pr != null ? pr.getProgressPercent() : 0.0;
                boolean fin = pr != null && pr.getIsFinished() == 1;
                totalDuration += dur;
                String cover = pod != null && pod.getCoverPath() != null
                        ? "/api/v1/podcasts/" + pod.getId() + "/cover"
                        : (pod != null ? pod.getImageUrl() : null);
                resolved.add(new ResolvedPlaylistItemView(
                        item.getId(), "PODCAST_EPISODE", ep.getId(), ep.getPodcastId(), item.getSortOrder(),
                        ep.getTitle(), pod != null ? pod.getTitle() : "Podcast",
                        cover, dur, curTime, pct, fin, ep.getIsDownloaded() == 1, item.getAddedAt()
                ));
            }
        }

        return new PlaylistView(
                rec.getId(), rec.getUserId(), rec.getLibraryId(), rec.getName(), rec.getDescription(),
                resolved.size(), totalDuration, resolved, rec.getCreatedAt(), rec.getUpdatedAt()
        );
    }
}
