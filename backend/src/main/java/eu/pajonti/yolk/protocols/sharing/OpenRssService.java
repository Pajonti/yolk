package eu.pajonti.yolk.protocols.sharing;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.opds.OpdsFeedService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Open Podcasting 2.0 RSS Feeds generator (REQ-12-06):
 * - Exposes a WORK, PODCAST, SERIES, SHELF, or PLAYLIST as an Apple Podcasts / AntennaPod / Pocket Casts feed.
 * - Lazy XML regeneration with itunes:, podcast:, and googleplay: namespaces.
 * - Supports preventIndexing (<itunes:block>yes</itunes:block>, <podcast:locked>yes</podcast:locked>).
 * - Staggered RFC-2822 pubDates preserve exact series/playlist ordering in podcast apps.
 */
@Service
public class OpenRssService {

    private static final Set<String> VALID_ENTITY_TYPES = Set.of("WORK", "PODCAST", "SERIES", "SHELF", "PLAYLIST");
    private static final DateTimeFormatter RFC_1123 = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

    public record RssFeedView(
            String id,
            String slug,
            String feedPath,
            String userId,
            String entityType,
            String entityId,
            String title,
            String description,
            String ownerName,
            String ownerEmail,
            boolean preventIndexing,
            String createdAt,
            String updatedAt
    ) {}

    public record CreateRssFeedRequest(
            String entityType,
            String entityId,
            String slug,
            String title,
            String description,
            String ownerName,
            String ownerEmail,
            Boolean preventIndexing
    ) {}

    public record ResolvedFeedItem(
            String mediaId,
            String title,
            String description,
            String author,
            String mimeType,
            long sizeBytes,
            int durationSeconds,
            Path diskPath,
            String coverWorkId
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final SettingsRegistry settingsRegistry;
    private final CatalogSecurityScope securityScope;
    private final SecretCryptoService crypto;
    private final AuditService auditService;

    public OpenRssService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            SettingsRegistry settingsRegistry,
            CatalogSecurityScope securityScope,
            SecretCryptoService crypto,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.settingsRegistry = settingsRegistry;
        this.securityScope = securityScope;
        this.crypto = crypto;
        this.auditService = auditService;
    }

    public List<RssFeedView> listFeeds(YolkPrincipal principal) {
        assertRssAllowed(principal);
        var query = readDsl.selectFrom(RssFeeds.RSS_FEEDS);
        List<RssFeedsRecord> rows = principal.isAdmin()
                ? query.orderBy(RssFeeds.RSS_FEEDS.CREATED_AT.desc()).fetch()
                : query.where(RssFeeds.RSS_FEEDS.USER_ID.eq(principal.userId()))
                        .orderBy(RssFeeds.RSS_FEEDS.CREATED_AT.desc()).fetch();
        return rows.stream().map(this::toView).toList();
    }

    @Transactional
    public RssFeedView createFeed(YolkPrincipal principal, CreateRssFeedRequest req) {
        assertRssAllowed(principal);
        if (req == null || req.entityId() == null || req.entityId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "entityId is required");
        }
        String type = req.entityType() == null ? "WORK" : req.entityType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_ENTITY_TYPES.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported entityType: " + type);
        }
        if ("WORK".equals(type)) {
            boolean visible = readDsl.fetchExists(readDsl.selectOne().from(Works.WORKS)
                    .where(Works.WORKS.ID.eq(req.entityId()).and(securityScope.visibleWorksCondition(principal))));
            if (!visible) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }

        String slug = sanitizeSlug(req.slug());
        if (slug.isBlank()) {
            slug = "yolk-" + crypto.randomToken(8).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        }
        if (writeDsl.fetchExists(writeDsl.selectOne().from(RssFeeds.RSS_FEEDS).where(RssFeeds.RSS_FEEDS.SLUG.eq(slug)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "RSS feed slug already exists: " + slug);
        }

        String title = req.title() != null && !req.title().isBlank() ? req.title().trim() : resolveDefaultTitle(type, req.entityId());
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(RssFeeds.RSS_FEEDS)
                .set(RssFeeds.RSS_FEEDS.ID, id)
                .set(RssFeeds.RSS_FEEDS.SLUG, slug)
                .set(RssFeeds.RSS_FEEDS.USER_ID, principal.userId())
                .set(RssFeeds.RSS_FEEDS.ENTITY_TYPE, type)
                .set(RssFeeds.RSS_FEEDS.ENTITY_ID, req.entityId().trim())
                .set(RssFeeds.RSS_FEEDS.TITLE, title)
                .set(RssFeeds.RSS_FEEDS.DESCRIPTION, req.description() != null ? req.description().trim() : "Open RSS feed from Yolk")
                .set(RssFeeds.RSS_FEEDS.OWNER_NAME, req.ownerName() != null && !req.ownerName().isBlank() ? req.ownerName().trim() : principal.username())
                .set(RssFeeds.RSS_FEEDS.OWNER_EMAIL, req.ownerEmail())
                .set(RssFeeds.RSS_FEEDS.PREVENT_INDEXING, req.preventIndexing() == null || req.preventIndexing() ? 1 : 0)
                .set(RssFeeds.RSS_FEEDS.METADATA_JSON, "{}")
                .set(RssFeeds.RSS_FEEDS.CREATED_AT, now)
                .set(RssFeeds.RSS_FEEDS.UPDATED_AT, now)
                .execute();

        auditService.record(AuditAction.RSS_FEED_CREATED, "SUCCESS", principal, "rss_feed", id,
                null, null, Map.of("slug", slug, "entityType", type, "entityId", req.entityId()));
        return toView(writeDsl.selectFrom(RssFeeds.RSS_FEEDS).where(RssFeeds.RSS_FEEDS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteFeed(YolkPrincipal principal, String id) {
        assertRssAllowed(principal);
        RssFeedsRecord rec = writeDsl.selectFrom(RssFeeds.RSS_FEEDS).where(RssFeeds.RSS_FEEDS.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "RSS feed not found");
        if (!rec.getUserId().equals(principal.userId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not allowed to delete this RSS feed");
        }
        writeDsl.deleteFrom(RssFeeds.RSS_FEEDS).where(RssFeeds.RSS_FEEDS.ID.eq(id)).execute();
    }

    // -------------------------------------------------------------------------
    // Public Feed Rendering & Media Streaming (/feed/{slug})
    // -------------------------------------------------------------------------

    public String renderRssXml(String slug, String baseUrl) {
        assertOpenRssEnabled();
        RssFeedsRecord feed = requireFeedBySlug(slug);
        List<ResolvedFeedItem> items = resolveFeedItems(feed);

        Instant anchorTime = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<rss version=\"2.0\"\n");
        sb.append("     xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\"\n");
        sb.append("     xmlns:podcast=\"https://podcastindex.org/namespace/1.0\"\n");
        sb.append("     xmlns:googleplay=\"http://www.google.com/schemas/play-podcasts/1.0\"\n");
        sb.append("     xmlns:atom=\"http://www.w3.org/2005/Atom\">\n");
        sb.append("  <channel>\n");
        sb.append("    <title>").append(esc(feed.getTitle())).append("</title>\n");
        sb.append("    <link>").append(esc(baseUrl)).append("/feed/").append(esc(slug)).append("</link>\n");
        sb.append("    <atom:link href=\"").append(esc(baseUrl)).append("/feed/").append(esc(slug)).append("\" rel=\"self\" type=\"application/rss+xml\"/>\n");
        sb.append("    <description>").append(esc(feed.getDescription() != null ? feed.getDescription() : feed.getTitle())).append("</description>\n");
        sb.append("    <language>en</language>\n");
        sb.append("    <generator>Yolk Open RSS</generator>\n");
        sb.append("    <itunes:author>").append(esc(feed.getOwnerName() != null ? feed.getOwnerName() : "Yolk")).append("</itunes:author>\n");
        sb.append("    <itunes:owner>\n");
        sb.append("      <itunes:name>").append(esc(feed.getOwnerName() != null ? feed.getOwnerName() : "Yolk")).append("</itunes:name>\n");
        if (feed.getOwnerEmail() != null && !feed.getOwnerEmail().isBlank()) {
            sb.append("      <itunes:email>").append(esc(feed.getOwnerEmail())).append("</itunes:email>\n");
        }
        sb.append("    </itunes:owner>\n");
        if (feed.getPreventIndexing() == 1) {
            sb.append("    <itunes:block>yes</itunes:block>\n");
            sb.append("    <googleplay:block>yes</googleplay:block>\n");
            sb.append("    <podcast:locked>yes</podcast:locked>\n");
        }
        sb.append("    <itunes:image href=\"").append(esc(baseUrl)).append("/feed/").append(esc(slug)).append("/cover\"/>\n");

        // Staggered pubDates (oldest first -> newest last, 1 hour apart) so podcast players keep exact order
        for (int i = 0; i < items.size(); i++) {
            ResolvedFeedItem item = items.get(i);
            Instant pubTime = anchorTime.minus(items.size() - 1L - i, ChronoUnit.HOURS);
            String mediaUrl = baseUrl + "/feed/" + slug + "/media/" + item.mediaId();
            sb.append("    <item>\n");
            sb.append("      <title>").append(esc(item.title())).append("</title>\n");
            sb.append("      <guid isPermaLink=\"false\">yolk:").append(esc(slug)).append(":").append(esc(item.mediaId())).append("</guid>\n");
            sb.append("      <pubDate>").append(RFC_1123.format(pubTime)).append("</pubDate>\n");
            sb.append("      <description>").append(esc(item.description() != null ? item.description() : item.title())).append("</description>\n");
            if (item.author() != null && !item.author().isBlank()) {
                sb.append("      <itunes:author>").append(esc(item.author())).append("</itunes:author>\n");
            }
            sb.append("      <itunes:duration>").append(Math.max(1, item.durationSeconds())).append("</itunes:duration>\n");
            sb.append("      <enclosure url=\"").append(esc(mediaUrl))
                    .append("\" length=\"").append(Math.max(0L, item.sizeBytes()))
                    .append("\" type=\"").append(esc(item.mimeType())).append("\"/>\n");
            sb.append("    </item>\n");
        }

        sb.append("  </channel>\n");
        sb.append("</rss>\n");
        return sb.toString();
    }

    public ResolvedFeedItem resolvePublicMedia(String slug, String mediaId) {
        assertOpenRssEnabled();
        RssFeedsRecord feed = requireFeedBySlug(slug);
        return resolveFeedItems(feed).stream()
                .filter(it -> it.mediaId().equals(mediaId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Media item not in RSS feed"));
    }

    public Optional<String> resolveCoverWorkId(String slug) {
        assertOpenRssEnabled();
        RssFeedsRecord feed = requireFeedBySlug(slug);
        return resolveFeedItems(feed).stream()
                .map(ResolvedFeedItem::coverWorkId)
                .filter(Objects::nonNull)
                .findFirst();
    }

    private List<ResolvedFeedItem> resolveFeedItems(RssFeedsRecord feed) {
        return switch (feed.getEntityType()) {
            case "WORK" -> resolveWorkItems(List.of(feed.getEntityId()));
            case "SERIES" -> {
                List<String> wIds = readDsl.select(WorkSeries.WORK_SERIES.WORK_ID)
                        .from(WorkSeries.WORK_SERIES)
                        .where(WorkSeries.WORK_SERIES.SERIES_ID.eq(feed.getEntityId()))
                        .orderBy(WorkSeries.WORK_SERIES.POSITION_NUM.asc().nullsLast())
                        .fetchInto(String.class);
                yield resolveWorkItems(wIds);
            }
            case "SHELF" -> {
                List<String> wIds = readDsl.select(ShelfItems.SHELF_ITEMS.WORK_ID)
                        .from(ShelfItems.SHELF_ITEMS)
                        .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(feed.getEntityId()))
                        .orderBy(ShelfItems.SHELF_ITEMS.SORT_ORDER.asc())
                        .fetchInto(String.class);
                yield resolveWorkItems(wIds);
            }
            case "PODCAST" -> resolvePodcastItems(feed.getEntityId());
            case "PLAYLIST" -> resolvePlaylistItems(feed.getEntityId());
            default -> List.of();
        };
    }

    private List<ResolvedFeedItem> resolveWorkItems(List<String> workIds) {
        if (workIds == null || workIds.isEmpty()) return List.of();
        List<ResolvedFeedItem> out = new ArrayList<>();
        for (String wid : workIds) {
            WorksRecord w = readDsl.selectFrom(Works.WORKS)
                    .where(Works.WORKS.ID.eq(wid).and(Works.WORKS.DELETED_AT.isNull())).fetchOne();
            if (w == null) continue;
            List<MediaFilesRecord> files = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(wid).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                    .orderBy(MediaFiles.MEDIA_FILES.SLOT.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                    .fetch();
            String author = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                    .from(Contributors.CONTRIBUTORS)
                    .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                    .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(wid))
                    .limit(1).fetchOneInto(String.class);
            for (MediaFilesRecord mf : files) {
                Path p = resolveMediaDiskPath(w, mf);
                if (p == null || !Files.isRegularFile(p)) continue;
                int dur = mf.getDurationSeconds() != null ? mf.getDurationSeconds().intValue() : 0;
                out.add(new ResolvedFeedItem(
                        mf.getId(),
                        w.getTitle(),
                        w.getDescription(),
                        author,
                        OpdsFeedService.mimeForFormat(mf.getFileType()),
                        mf.getSizeBytes(),
                        dur,
                        p,
                        w.getId()
                ));
            }
        }
        return out;
    }

    private List<ResolvedFeedItem> resolvePodcastItems(String podcastId) {
        PodcastsRecord pod = readDsl.selectFrom(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(podcastId)).fetchOne();
        if (pod == null) return List.of();
        List<PodcastEpisodesRecord> eps = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                .where(PodcastEpisodes.PODCAST_EPISODES.PODCAST_ID.eq(podcastId))
                .and(PodcastEpisodes.PODCAST_EPISODES.IS_DOWNLOADED.eq(1))
                .orderBy(PodcastEpisodes.PODCAST_EPISODES.PUBLISHED_AT.desc())
                .fetch();
        List<ResolvedFeedItem> out = new ArrayList<>();
        for (PodcastEpisodesRecord ep : eps) {
            if (ep.getFilePath() == null) continue;
            Path p = Path.of(ep.getFilePath());
            if (!Files.isRegularFile(p)) continue;
            out.add(new ResolvedFeedItem(
                    ep.getId(), ep.getTitle(), ep.getDescription(), pod.getAuthor(),
                    ep.getEnclosureType() != null && !ep.getEnclosureType().isBlank() ? ep.getEnclosureType() : "audio/mpeg",
                    ep.getFileSizeBytes(),
                    ep.getDurationSeconds() != null ? ep.getDurationSeconds().intValue() : 0,
                    p, null
            ));
        }
        return out;
    }

    private List<ResolvedFeedItem> resolvePlaylistItems(String playlistId) {
        List<PlaylistItemsRecord> rows = readDsl.selectFrom(PlaylistItems.PLAYLIST_ITEMS)
                .where(PlaylistItems.PLAYLIST_ITEMS.PLAYLIST_ID.eq(playlistId))
                .orderBy(PlaylistItems.PLAYLIST_ITEMS.SORT_ORDER.asc())
                .fetch();
        List<ResolvedFeedItem> out = new ArrayList<>();
        for (PlaylistItemsRecord r : rows) {
            if ("WORK".equals(r.getItemType())) {
                out.addAll(resolveWorkItems(List.of(r.getItemId())));
            } else if ("PODCAST_EPISODE".equals(r.getItemType())) {
                PodcastEpisodesRecord ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                        .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(r.getItemId())).fetchOne();
                if (ep != null && ep.getFilePath() != null && Files.isRegularFile(Path.of(ep.getFilePath()))) {
                    out.add(new ResolvedFeedItem(
                            ep.getId(), ep.getTitle(), ep.getDescription(), null,
                            ep.getEnclosureType() != null ? ep.getEnclosureType() : "audio/mpeg",
                            ep.getFileSizeBytes(),
                            ep.getDurationSeconds() != null ? ep.getDurationSeconds().intValue() : 0,
                            Path.of(ep.getFilePath()), null
                    ));
                }
            }
        }
        return out;
    }

    private Path resolveMediaDiskPath(WorksRecord w, MediaFilesRecord mf) {
        if (w.getLibraryRootId() == null || mf.getRelPath() == null) return null;
        String root = readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                .from(LibraryRoots.LIBRARY_ROOTS)
                .where(LibraryRoots.LIBRARY_ROOTS.ID.eq(w.getLibraryRootId()))
                .fetchOneInto(String.class);
        if (root == null) return null;
        Path rootPath = Path.of(root).toAbsolutePath().normalize();
        Path resolved = rootPath.resolve(mf.getRelPath()).normalize();
        return resolved.startsWith(rootPath) ? resolved : null;
    }

    private String resolveDefaultTitle(String entityType, String entityId) {
        return switch (entityType) {
            case "WORK" -> Optional.ofNullable(readDsl.select(Works.WORKS.TITLE).from(Works.WORKS).where(Works.WORKS.ID.eq(entityId)).fetchOneInto(String.class)).orElse("Yolk Work Feed");
            case "PODCAST" -> Optional.ofNullable(readDsl.select(Podcasts.PODCASTS.TITLE).from(Podcasts.PODCASTS).where(Podcasts.PODCASTS.ID.eq(entityId)).fetchOneInto(String.class)).orElse("Yolk Podcast Feed");
            case "SERIES" -> Optional.ofNullable(readDsl.select(Series.SERIES.TITLE).from(Series.SERIES).where(Series.SERIES.ID.eq(entityId)).fetchOneInto(String.class)).orElse("Yolk Series Feed");
            case "SHELF" -> Optional.ofNullable(readDsl.select(Shelves.SHELVES.NAME).from(Shelves.SHELVES).where(Shelves.SHELVES.ID.eq(entityId)).fetchOneInto(String.class)).orElse("Yolk Shelf Feed");
            case "PLAYLIST" -> Optional.ofNullable(readDsl.select(Playlists.PLAYLISTS.NAME).from(Playlists.PLAYLISTS).where(Playlists.PLAYLISTS.ID.eq(entityId)).fetchOneInto(String.class)).orElse("Yolk Playlist Feed");
            default -> "Yolk RSS Feed";
        };
    }

    private RssFeedsRecord requireFeedBySlug(String slug) {
        RssFeedsRecord rec = readDsl.selectFrom(RssFeeds.RSS_FEEDS).where(RssFeeds.RSS_FEEDS.SLUG.eq(slug)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "RSS feed not found");
        return rec;
    }

    private void assertOpenRssEnabled() {
        if (!settingsRegistry.getBoolean("rss.open_feeds_enabled")) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Open RSS feeds are disabled");
        }
    }

    private void assertRssAllowed(YolkPrincipal principal) {
        if (principal.isRequesterOnly() || !principal.has(Permission.CAN_CREATE_RSS)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_CREATE_RSS permission");
        }
    }

    private RssFeedView toView(RssFeedsRecord r) {
        return new RssFeedView(
                r.getId(), r.getSlug(), "/feed/" + r.getSlug(), r.getUserId(),
                r.getEntityType(), r.getEntityId(), r.getTitle(), r.getDescription(),
                r.getOwnerName(), r.getOwnerEmail(), r.getPreventIndexing() == 1,
                r.getCreatedAt(), r.getUpdatedAt()
        );
    }

    private static String sanitizeSlug(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
