package eu.pajonti.yolk.protocols.sharing;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.*;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.protocols.opds.OpdsFeedService;
import eu.pajonti.yolk.security.Argon2PasswordService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * Password-Protected Public Shares (REQ-12-06):
 * - Exposes a Work or Podcast Episode under /share/{slug} with optional Argon2id password,
 *   expiration date (410 Gone), downloadable toggle, and extracted dominant cover accent color.
 * - Signed HttpOnly unlock cookie (`yolk_share_<slug>`) verified via HMAC-SHA256.
 * - Standalone zero-dependency HTML player supporting ?t=<sec> deep-link and 30-day resume cookie.
 */
@Service
public class PublicShareService {

    public record PublicShareView(
            String id,
            String slug,
            String sharePath,
            String itemType,
            String itemId,
            String itemTitle,
            boolean passwordProtected,
            boolean downloadable,
            String accentColor,
            String expiresAt,
            int viewCount,
            String createdBy,
            String createdAt
    ) {}

    public record CreatePublicShareRequest(
            String itemType,
            String itemId,
            String slug,
            String password,
            Boolean downloadable,
            String expiresAt
    ) {}

    public record ResolvedShareMedia(
            PublicSharesRecord share,
            String title,
            String author,
            String description,
            Path diskPath,
            String fileName,
            String mimeType,
            boolean audio,
            String coverWorkId
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final SettingsRegistry settingsRegistry;
    private final CatalogSecurityScope securityScope;
    private final CoverStorageService coverStorageService;
    private final Argon2PasswordService passwordService;
    private final SecretCryptoService crypto;
    private final AuditService auditService;

    public PublicShareService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            SettingsRegistry settingsRegistry,
            CatalogSecurityScope securityScope,
            CoverStorageService coverStorageService,
            Argon2PasswordService passwordService,
            SecretCryptoService crypto,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.settingsRegistry = settingsRegistry;
        this.securityScope = securityScope;
        this.coverStorageService = coverStorageService;
        this.passwordService = passwordService;
        this.crypto = crypto;
        this.auditService = auditService;
    }

    public List<PublicShareView> listShares(YolkPrincipal principal) {
        assertShareAllowed(principal);
        var q = readDsl.selectFrom(PublicShares.PUBLIC_SHARES);
        List<PublicSharesRecord> rows = principal.isAdmin()
                ? q.orderBy(PublicShares.PUBLIC_SHARES.CREATED_AT.desc()).fetch()
                : q.where(PublicShares.PUBLIC_SHARES.CREATED_BY.eq(principal.userId()))
                        .orderBy(PublicShares.PUBLIC_SHARES.CREATED_AT.desc()).fetch();
        return rows.stream().map(this::toView).toList();
    }

    @Transactional
    public PublicShareView createShare(YolkPrincipal principal, CreatePublicShareRequest req) {
        assertShareAllowed(principal);
        if (req == null || req.itemId() == null || req.itemId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "itemId is required");
        }
        String type = req.itemType() == null ? "WORK" : req.itemType().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("WORK", "PODCAST_EPISODE").contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported itemType: " + type);
        }
        if ("WORK".equals(type)) {
            boolean vis = readDsl.fetchExists(readDsl.selectOne().from(Works.WORKS)
                    .where(Works.WORKS.ID.eq(req.itemId()).and(securityScope.visibleWorksCondition(principal))));
            if (!vis) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Work not found");
        }
        if (req.expiresAt() != null && !req.expiresAt().isBlank()) {
            try { Instant.parse(req.expiresAt()); }
            catch (Exception e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid ISO-8601 expiresAt"); }
        }

        String slug = sanitizeSlug(req.slug());
        if (slug.isBlank()) {
            slug = crypto.randomToken(8).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        }
        if (writeDsl.fetchExists(writeDsl.selectOne().from(PublicShares.PUBLIC_SHARES).where(PublicShares.PUBLIC_SHARES.SLUG.eq(slug)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Public share slug already exists: " + slug);
        }

        String pwHash = (req.password() != null && !req.password().isBlank()) ? passwordService.hash(req.password()) : null;
        String accent = "WORK".equals(type) ? extractDominantCoverColor(req.itemId()) : "#10b981";
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();

        writeDsl.insertInto(PublicShares.PUBLIC_SHARES)
                .set(PublicShares.PUBLIC_SHARES.ID, id)
                .set(PublicShares.PUBLIC_SHARES.SLUG, slug)
                .set(PublicShares.PUBLIC_SHARES.ITEM_TYPE, type)
                .set(PublicShares.PUBLIC_SHARES.ITEM_ID, req.itemId().trim())
                .set(PublicShares.PUBLIC_SHARES.PASSWORD_HASH, pwHash)
                .set(PublicShares.PUBLIC_SHARES.IS_DOWNLOADABLE, Boolean.TRUE.equals(req.downloadable()) ? 1 : 0)
                .set(PublicShares.PUBLIC_SHARES.ACCENT_COLOR, accent)
                .set(PublicShares.PUBLIC_SHARES.EXPIRES_AT, req.expiresAt() != null && !req.expiresAt().isBlank() ? req.expiresAt().trim() : null)
                .set(PublicShares.PUBLIC_SHARES.VIEW_COUNT, 0)
                .set(PublicShares.PUBLIC_SHARES.CREATED_BY, principal.userId())
                .set(PublicShares.PUBLIC_SHARES.CREATED_AT, now)
                .execute();

        auditService.record(AuditAction.PUBLIC_SHARE_CREATED, "SUCCESS", principal, "public_share", id,
                null, null, Map.of("slug", slug, "itemType", type, "passwordProtected", pwHash != null));
        return toView(writeDsl.selectFrom(PublicShares.PUBLIC_SHARES).where(PublicShares.PUBLIC_SHARES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteShare(YolkPrincipal principal, String id) {
        assertShareAllowed(principal);
        PublicSharesRecord rec = writeDsl.selectFrom(PublicShares.PUBLIC_SHARES).where(PublicShares.PUBLIC_SHARES.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Public share not found");
        if (!rec.getCreatedBy().equals(principal.userId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not allowed to delete this share");
        }
        writeDsl.deleteFrom(PublicShares.PUBLIC_SHARES).where(PublicShares.PUBLIC_SHARES.ID.eq(id)).execute();
    }

    // -------------------------------------------------------------------------
    // Public Resolution, Password Verification & Signed Unlock Cookie
    // -------------------------------------------------------------------------

    public PublicSharesRecord requireActiveShare(String slug) {
        if (!settingsRegistry.getBoolean("shares.public_enabled")) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Public shares are disabled");
        }
        PublicSharesRecord share = readDsl.selectFrom(PublicShares.PUBLIC_SHARES)
                .where(PublicShares.PUBLIC_SHARES.SLUG.eq(slug)).fetchOne();
        if (share == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Share link not found");
        if (share.getExpiresAt() != null && !share.getExpiresAt().isBlank()) {
            if (Instant.now().isAfter(Instant.parse(share.getExpiresAt()))) {
                throw new ResponseStatusException(HttpStatus.GONE, "This share link has expired");
            }
        }
        return share;
    }

    public boolean isUnlocked(PublicSharesRecord share, String unlockCookieValue) {
        if (share.getPasswordHash() == null || share.getPasswordHash().isBlank()) return true;
        if (unlockCookieValue == null || unlockCookieValue.isBlank()) return false;
        String payload = share.getId() + ":" + share.getSlug();
        return crypto.verifyHmacSha256(payload, unlockCookieValue);
    }

    public String verifyPasswordAndIssueCookie(String slug, String password) {
        PublicSharesRecord share = requireActiveShare(slug);
        if (share.getPasswordHash() == null || share.getPasswordHash().isBlank()) {
            return crypto.hmacSha256Base64Url(share.getId() + ":" + share.getSlug());
        }
        if (password == null || !passwordService.verifyOrDummy(password, share.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Incorrect share password");
        }
        return crypto.hmacSha256Base64Url(share.getId() + ":" + share.getSlug());
    }

    public String unlockCookieName(String slug) {
        return "yolk_share_" + slug.replaceAll("[^a-zA-Z0-9_-]", "");
    }

    @Transactional
    public void incrementViewCount(String shareId) {
        writeDsl.update(PublicShares.PUBLIC_SHARES)
                .set(PublicShares.PUBLIC_SHARES.VIEW_COUNT, PublicShares.PUBLIC_SHARES.VIEW_COUNT.plus(1))
                .where(PublicShares.PUBLIC_SHARES.ID.eq(shareId))
                .execute();
    }

    public ResolvedShareMedia resolveMedia(PublicSharesRecord share) {
        if ("PODCAST_EPISODE".equals(share.getItemType())) {
            PodcastEpisodesRecord ep = readDsl.selectFrom(PodcastEpisodes.PODCAST_EPISODES)
                    .where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(share.getItemId())).fetchOne();
            if (ep == null || ep.getFilePath() == null || !Files.isRegularFile(Path.of(ep.getFilePath()))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shared episode file unavailable");
            }
            Path p = Path.of(ep.getFilePath());
            String mime = ep.getEnclosureType() != null && !ep.getEnclosureType().isBlank() ? ep.getEnclosureType() : "audio/mpeg";
            return new ResolvedShareMedia(share, ep.getTitle(), "", ep.getDescription(), p, p.getFileName().toString(), mime, true, null);
        }

        WorksRecord w = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(share.getItemId()).and(Works.WORKS.DELETED_AT.isNull())).fetchOne();
        if (w == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shared work not found");
        MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .limit(1).fetchOne();
        if (mf == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No media file attached");
        String root = w.getLibraryRootId() == null ? null : readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                .from(LibraryRoots.LIBRARY_ROOTS).where(LibraryRoots.LIBRARY_ROOTS.ID.eq(w.getLibraryRootId())).fetchOneInto(String.class);
        if (root == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library root missing");
        Path rootPath = Path.of(root).toAbsolutePath().normalize();
        Path disk = rootPath.resolve(mf.getRelPath()).normalize();
        if (!disk.startsWith(rootPath) || !Files.isRegularFile(disk)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Shared file missing on disk");
        }
        String author = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(w.getId())).limit(1).fetchOneInto(String.class);
        String mime = OpdsFeedService.mimeForFormat(mf.getFileType());
        boolean audio = "AUDIOBOOK".equalsIgnoreCase(mf.getSlot()) || mime.startsWith("audio/");
        return new ResolvedShareMedia(share, w.getTitle(), author != null ? author : "", w.getDescription(), disk, disk.getFileName().toString(), mime, audio, w.getId());
    }

    public String renderPasswordGateHtml(PublicSharesRecord share, String errorMsg) {
        String accent = share.getAccentColor() != null ? share.getAccentColor() : "#10b981";
        String errBlock = errorMsg != null ? "<p style=\"color:#f87171;margin:0 0 12px\">" + esc(errorMsg) + "</p>" : "";
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width,initial-scale=1"/>
                  <title>Protected Share — Yolk</title>
                  <style>
                    body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#0f172a;color:#f8fafc;font-family:system-ui,sans-serif;}
                    .card{background:#1e293b;border-top:4px solid %s;border-radius:12px;padding:32px;max-width:380px;width:90%%;box-shadow:0 20px 50px rgba(0,0,0,.4);}
                    input{width:100%%;box-sizing:border-box;padding:10px 12px;border-radius:8px;border:1px solid #334155;background:#0f172a;color:#fff;margin:8px 0 16px;}
                    button{width:100%%;padding:11px;border:0;border-radius:8px;background:%s;color:#0f172a;font-weight:700;cursor:pointer;}
                  </style>
                </head>
                <body>
                  <div class="card">
                    <h2 style="margin-top:0">Password Required</h2>
                    <p style="color:#94a3b8;font-size:14px">Enter the password to access this shared item.</p>
                    %s
                    <form method="post" action="/share/%s/unlock">
                      <input type="password" name="password" placeholder="Password" required autofocus/>
                      <button type="submit">Unlock</button>
                    </form>
                  </div>
                </body>
                </html>
                """.formatted(esc(accent), esc(accent), errBlock, esc(share.getSlug()));
    }

    public String renderSharePageHtml(ResolvedShareMedia media, Integer startSeconds) {
        PublicSharesRecord share = media.share();
        String accent = share.getAccentColor() != null ? share.getAccentColor() : "#10b981";
        String slug = share.getSlug();
        String dlHtml = share.getIsDownloadable() == 1
                ? "<a class=\"btn\" href=\"/share/" + esc(slug) + "/download\">Download (" + esc(media.fileName()) + ")</a>"
                : "<span class=\"badge\">Streaming / View Only</span>";
        String playerHtml = media.audio()
                ? """
                  <audio id="yolkPlayer" controls preload="metadata" style="width:100%%;margin:18px 0" src="/share/%s/stream"></audio>
                  <script>
                  (function(){
                    var a=document.getElementById('yolkPlayer');
                    var key='yolk_share_pos_%s';
                    var start=%d;
                    function getCookie(n){var m=document.cookie.match(new RegExp('(?:^|; )'+n+'=([^;]*)'));return m?parseFloat(m[1]):0;}
                    a.addEventListener('loadedmetadata',function(){
                      var t=start>0?start:getCookie(key);
                      if(t>0 && (!a.duration || t<a.duration-2)) a.currentTime=t;
                    });
                    a.addEventListener('timeupdate',function(){
                      if(Math.floor(a.currentTime)%%5===0){
                        document.cookie=key+'='+Math.floor(a.currentTime)+'; max-age='+(30*86400)+'; path=/share/%s; SameSite=Lax';
                      }
                    });
                  })();
                  </script>
                  """.formatted(esc(slug), esc(slug.replaceAll("[^a-zA-Z0-9_]", "")), startSeconds != null ? Math.max(0, startSeconds) : 0, esc(slug))
                : "<p style=\"color:#cbd5e1;font-size:14px\">Format: <strong>" + esc(media.mimeType()) + "</strong></p>";

        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width,initial-scale=1"/>
                  <title>%s — Shared via Yolk</title>
                  <style>
                    body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:radial-gradient(circle at top,%s33,#0f172a 65%%);color:#f8fafc;font-family:system-ui,sans-serif;padding:20px;}
                    .card{background:#1e293bee;border:1px solid %s66;border-radius:16px;padding:28px;max-width:540px;width:100%%;box-shadow:0 24px 60px rgba(0,0,0,.45);}
                    .btn{display:inline-block;padding:10px 18px;border-radius:8px;background:%s;color:#0f172a;font-weight:700;text-decoration:none;}
                    .badge{display:inline-block;padding:6px 12px;border-radius:999px;background:#334155;color:#cbd5e1;font-size:12px;}
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div style="font-size:12px;text-transform:uppercase;letter-spacing:.08em;color:%s;margin-bottom:6px">Shared via Yolk</div>
                    <h1 style="margin:0 0 6px;font-size:24px">%s</h1>
                    <div style="color:#94a3b8;margin-bottom:14px">%s</div>
                    %s
                    <p style="color:#cbd5e1;line-height:1.5;font-size:14px">%s</p>
                    <div style="margin-top:20px">%s</div>
                  </div>
                </body>
                </html>
                """.formatted(
                esc(media.title()), esc(accent), esc(accent), esc(accent), esc(accent),
                esc(media.title()), esc(media.author()), playerHtml,
                esc(media.description() != null ? media.description() : ""), dlHtml
        );
    }

    private String extractDominantCoverColor(String workId) {
        try {
            Optional<Path> p = coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.SM)
                    .or(() -> coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.AUDIO, CoverStorageService.CoverSize.SM));
            if (p.isEmpty()) return "#10b981";
            BufferedImage img = ImageIO.read(p.get().toFile());
            if (img == null) return "#10b981";
            long r = 0, g = 0, b = 0, n = 0;
            int stepX = Math.max(1, img.getWidth() / 16);
            int stepY = Math.max(1, img.getHeight() / 16);
            for (int y = 0; y < img.getHeight(); y += stepY) {
                for (int x = 0; x < img.getWidth(); x += stepX) {
                    int rgb = img.getRGB(x, y);
                    r += (rgb >> 16) & 0xFF;
                    g += (rgb >> 8) & 0xFF;
                    b += rgb & 0xFF;
                    n++;
                }
            }
            if (n == 0) return "#10b981";
            return String.format("#%02x%02x%02x", (int) (r / n), (int) (g / n), (int) (b / n));
        } catch (Exception e) {
            return "#10b981";
        }
    }

    private void assertShareAllowed(YolkPrincipal principal) {
        if (principal.isRequesterOnly() || !principal.has(Permission.CAN_SHARE_PUBLIC)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_SHARE_PUBLIC permission");
        }
    }

    private PublicShareView toView(PublicSharesRecord r) {
        String title = "WORK".equals(r.getItemType())
                ? Optional.ofNullable(readDsl.select(Works.WORKS.TITLE).from(Works.WORKS).where(Works.WORKS.ID.eq(r.getItemId())).fetchOneInto(String.class)).orElse(r.getItemId())
                : Optional.ofNullable(readDsl.select(PodcastEpisodes.PODCAST_EPISODES.TITLE).from(PodcastEpisodes.PODCAST_EPISODES).where(PodcastEpisodes.PODCAST_EPISODES.ID.eq(r.getItemId())).fetchOneInto(String.class)).orElse(r.getItemId());
        return new PublicShareView(
                r.getId(), r.getSlug(), "/share/" + r.getSlug(), r.getItemType(), r.getItemId(), title,
                r.getPasswordHash() != null && !r.getPasswordHash().isBlank(),
                r.getIsDownloadable() == 1, r.getAccentColor(), r.getExpiresAt(),
                r.getViewCount(), r.getCreatedBy(), r.getCreatedAt()
        );
    }

    private static String sanitizeSlug(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
