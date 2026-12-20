package eu.pajonti.yolk.protocols.eink;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.ShelvesRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.protocols.opds.OpdsFeedService;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Argon2PasswordService;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * E-Ink Lite HTML Mode (/lite) — zero heavy JS, zero CSS animations/blur, pure monochrome black-on-white
 * high-contrast server-rendered HTML with classic link pagination, FTS5 search, 1-tap downloads,
 * and Magic Link / QR Code Remote Login for Kindle, Kobo, Tolino & Boox browsers (REQ-12-08).
 */
@RestController
@RequestMapping("/lite")
public class EinkLiteController {

    private static final int PAGE_SIZE = 15;

    private final RemoteAuthService remoteAuthService;
    private final SessionService sessionService;
    private final UserService userService;
    private final Argon2PasswordService passwordService;
    private final CatalogSecurityScope securityScope;
    private final ReaderFileResolver fileResolver;
    private final DSLContext readDsl;

    public EinkLiteController(
            RemoteAuthService remoteAuthService,
            SessionService sessionService,
            UserService userService,
            Argon2PasswordService passwordService,
            CatalogSecurityScope securityScope,
            ReaderFileResolver fileResolver,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.remoteAuthService = remoteAuthService;
        this.sessionService = sessionService;
        this.userService = userService;
        this.passwordService = passwordService;
        this.securityScope = securityScope;
        this.fileResolver = fileResolver;
        this.readDsl = readDsl;
    }

    @GetMapping({"", "/"})
    public ResponseEntity<Void> index() {
        remoteAuthService.assertLiteEnabled();
        String target = AuthContext.current().isPresent() ? "/lite/catalog" : "/lite/login";
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, target).build();
    }

    @GetMapping(value = "/login", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> loginPage(
            @RequestParam(required = false) String error,
            HttpServletRequest req
    ) {
        remoteAuthService.assertLiteEnabled();
        if (AuthContext.current().isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, "/lite/catalog").build();
        }
        String baseUrl = ServletUriComponentsBuilder.fromRequestUri(req).replacePath("").replaceQuery(null).build().toUriString();
        String label = RemoteAuthController.detectEinkDeviceLabel(req.getHeader("User-Agent"));
        RemoteAuthService.RemoteInitResponse init = remoteAuthService.init(baseUrl, label, req.getRemoteAddr());

        String errHtml = (error != null && !error.isBlank())
                ? "<div class=\"box err\"><strong>Notice:</strong> " + esc(error) + "</div>" : "";

        String body = """
                <h1>Yolk E-Ink Login</h1>
                %s
                <div class="box">
                  <h2>Option 1: Scan QR Code (No Keyboard Needed)</h2>
                  <p>Scan this QR code with your phone or visit <strong>%s</strong> and enter the code below:</p>
                  <div class="qr">%s</div>
                  <div class="code">%s</div>
                  <form method="post" action="/lite/login/check">
                    <input type="hidden" name="code" value="%s"/>
                    <input type="hidden" name="pollSecret" value="%s"/>
                    <button type="submit" class="btn">I Approved on My Phone — Continue</button>
                  </form>
                </div>
                <div class="box">
                  <h2>Option 2: Username &amp; Password</h2>
                  <form method="post" action="/lite/login/password">
                    <label>Username<br/><input type="text" name="username" required/></label><br/>
                    <label>Password<br/><input type="password" name="password" required/></label><br/>
                    <button type="submit" class="btn">Sign In</button>
                  </form>
                </div>
                """.formatted(errHtml, esc(init.approveUrl()), init.qrSvg(), esc(init.code()), esc(init.code()), esc(init.pollSecret()));

        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(renderEinkShell("Yolk E-Ink Login", body, null, null));
    }

    @PostMapping(value = "/login/check", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> checkRemoteApproval(
            @RequestParam String code,
            @RequestParam String pollSecret,
            HttpServletRequest req,
            HttpServletResponse resp
    ) {
        remoteAuthService.assertLiteEnabled();
        var outcome = remoteAuthService.poll(code, pollSecret, req.getRemoteAddr(), req.getHeader("User-Agent"));
        if (outcome.authenticated() && outcome.issuedSession() != null) {
            sessionService.writeAuthCookies(req, resp, outcome.issuedSession());
            return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/lite/catalog").build();
        }
        String msg = "PENDING".equals(outcome.status())
                ? "Not approved yet. Approve code " + code + " on your phone first, then tap Continue again."
                : "Code status: " + outcome.status() + ". Please reload to generate a new QR code.";
        String body = """
                <h1>Waiting for Approval</h1>
                <div class="box"><p>%s</p>
                  <form method="post" action="/lite/login/check">
                    <input type="hidden" name="code" value="%s"/>
                    <input type="hidden" name="pollSecret" value="%s"/>
                    <button type="submit" class="btn">Check Again</button>
                  </form>
                  <p><a href="/lite/login">Generate a New QR Code</a></p>
                </div>
                """.formatted(esc(msg), esc(code), esc(pollSecret));
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(renderEinkShell("Waiting — Yolk E-Ink", body, null, null));
    }

    @PostMapping(value = "/login/password", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> loginPassword(
            @RequestParam String username,
            @RequestParam String password,
            HttpServletRequest req,
            HttpServletResponse resp
    ) {
        remoteAuthService.assertLiteEnabled();
        Optional<UsersRecord> userOpt = userService.findRecordByUsername(username == null ? "" : username.trim());
        boolean ok = userOpt.isPresent()
                && userOpt.get().getIsActive() == 1
                && userOpt.get().getIsLocked() == 0
                && passwordService.verifyOrDummy(password == null ? "" : password, userOpt.get().getPasswordHash());
        if (!ok) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.LOCATION, "/lite/login?error=Invalid+credentials").build();
        }
        SessionService.IssuedSession session = sessionService.createSession(
                userOpt.get(), true, req.getRemoteAddr(), req.getHeader("User-Agent"));
        sessionService.writeAuthCookies(req, resp, session);
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/lite/catalog").build();
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest req, HttpServletResponse resp) {
        sessionService.clearAuthCookies(req, resp);
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/lite/login").build();
    }

    @GetMapping(value = "/catalog", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> catalog(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "shelfId", required = false) String shelfId,
            @RequestParam(defaultValue = "0") int page,
            HttpServletRequest req
    ) {
        remoteAuthService.assertLiteEnabled();
        Optional<YolkPrincipal> principalOpt = AuthContext.current();
        if (principalOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, "/lite/login").build();
        }
        YolkPrincipal principal = principalOpt.get();
        if (principal.isRequesterOnly()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requester accounts cannot browse E-Ink catalog");
        }

        int safePage = Math.max(0, page);
        Condition cond = securityScope.visibleWorksCondition(principal);
        if (q != null && !q.isBlank()) {
            String fts = CatalogService.toFtsQuery(q);
            if (!fts.isEmpty()) {
                List<String> matched = readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ?", fts)
                        .getValues(0, String.class);
                cond = matched.isEmpty() ? DSL.falseCondition() : cond.and(Works.WORKS.ID.in(matched));
            }
        }
        if (shelfId != null && !shelfId.isBlank()) {
            cond = cond.and(DSL.exists(DSL.selectOne().from(ShelfItems.SHELF_ITEMS)
                    .where(ShelfItems.SHELF_ITEMS.SHELF_ID.eq(shelfId).and(ShelfItems.SHELF_ITEMS.WORK_ID.eq(Works.WORKS.ID)))));
        }

        Long total = readDsl.selectCount().from(Works.WORKS).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        List<WorksRecord> rows = readDsl.selectFrom(Works.WORKS)
                .where(cond)
                .orderBy(Works.WORKS.ADDED_AT.desc(), Works.WORKS.ID.desc())
                .limit(PAGE_SIZE + 1)
                .offset(safePage * PAGE_SIZE)
                .fetch();
        boolean hasNext = rows.size() > PAGE_SIZE;
        if (hasNext) rows = rows.subList(0, PAGE_SIZE);

        List<ShelvesRecord> shelves = readDsl.selectFrom(Shelves.SHELVES)
                .where(Shelves.SHELVES.USER_ID.eq(principal.userId()).or(Shelves.SHELVES.IS_PUBLIC.eq(1)))
                .orderBy(Shelves.SHELVES.NAME.asc())
                .limit(12)
                .fetch();

        StringBuilder sb = new StringBuilder();
        sb.append("<form method=\"get\" action=\"/lite/catalog\" class=\"search\">");
        sb.append("<input type=\"text\" name=\"q\" value=\"").append(esc(q == null ? "" : q)).append("\" placeholder=\"Search title, author, series...\"/> ");
        sb.append("<button type=\"submit\" class=\"btn\">Search</button>");
        if ((q != null && !q.isBlank()) || (shelfId != null && !shelfId.isBlank())) {
            sb.append(" <a class=\"btn\" href=\"/lite/catalog\">Clear</a>");
        }
        sb.append("</form>");

        if (!shelves.isEmpty()) {
            sb.append("<div class=\"shelves\"><strong>Shelves:</strong> <a href=\"/lite/catalog\">All</a>");
            for (ShelvesRecord s : shelves) {
                sb.append(" | <a href=\"/lite/catalog?shelfId=").append(urlEnc(s.getId())).append("\">").append(esc(s.getName())).append("</a>");
            }
            sb.append("</div>");
        }

        sb.append("<p>Showing ").append(rows.size()).append(" of ").append(totalCount).append(" books (Page ").append(safePage + 1).append(")</p>");
        if (rows.isEmpty()) {
            sb.append("<div class=\"box\">No books match your filter.</div>");
        } else {
            sb.append("<table class=\"list\"><thead><tr><th>Title</th><th>Author</th><th>Download</th></tr></thead><tbody>");
            for (WorksRecord w : rows) {
                String author = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                        .from(Contributors.CONTRIBUTORS)
                        .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                        .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(w.getId()))
                        .limit(1).fetchOneInto(String.class);
                MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                        .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w.getId())
                                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                                .and(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED.eq(0)))
                        .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc())
                        .limit(1).fetchOne();
                sb.append("<tr>");
                sb.append("<td><a href=\"/lite/works/").append(esc(w.getId())).append("\"><strong>").append(esc(w.getTitle())).append("</strong></a></td>");
                sb.append("<td>").append(esc(author != null ? author : "—")).append("</td>");
                sb.append("<td>");
                if (mf != null) {
                    sb.append("<a class=\"btn\" href=\"/lite/download/").append(esc(mf.getId())).append("\">")
                            .append(esc(mf.getFileType())).append("</a>");
                } else {
                    sb.append("—");
                }
                sb.append("</td></tr>");
            }
            sb.append("</tbody></table>");
        }

        // Classic link pagination (zero JS infinite scroll!)
        sb.append("<div class=\"pager\">");
        String qParam = (q != null && !q.isBlank()) ? "&q=" + urlEnc(q) : "";
        String sParam = (shelfId != null && !shelfId.isBlank()) ? "&shelfId=" + urlEnc(shelfId) : "";
        if (safePage > 0) {
            sb.append("<a class=\"btn\" href=\"/lite/catalog?page=").append(safePage - 1).append(qParam).append(sParam).append("\">&laquo; Previous</a> ");
        }
        if (hasNext) {
            sb.append("<a class=\"btn\" href=\"/lite/catalog?page=").append(safePage + 1).append(qParam).append(sParam).append("\">Next &raquo;</a>");
        }
        sb.append("</div>");

        String csrf = SessionService.extractCookie(req, SessionService.COOKIE_CSRF);
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .body(renderEinkShell("Catalog — Yolk E-Ink", sb.toString(), principal.username(), csrf));
    }

    @GetMapping(value = "/works/{workId}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> workDetail(@PathVariable String workId, HttpServletRequest req) {
        remoteAuthService.assertLiteEnabled();
        Optional<YolkPrincipal> principalOpt = AuthContext.current();
        if (principalOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, "/lite/login").build();
        }
        YolkPrincipal principal = principalOpt.get();
        WorksRecord w = readDsl.selectFrom(Works.WORKS)
                .where(Works.WORKS.ID.eq(workId).and(securityScope.visibleWorksCondition(principal)))
                .fetchOne();
        if (w == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Book not found");

        List<String> authors = readDsl.select(Contributors.CONTRIBUTORS.NAME)
                .from(Contributors.CONTRIBUTORS)
                .join(WorkContributors.WORK_CONTRIBUTORS).on(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(Contributors.CONTRIBUTORS.ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(workId))
                .fetchInto(String.class);
        List<MediaFilesRecord> files = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId)
                        .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                        .and(MediaFiles.MEDIA_FILES.IS_FOLDER_BASED.eq(0)))
                .fetch();

        StringBuilder sb = new StringBuilder();
        sb.append("<p><a class=\"btn\" href=\"/lite/catalog\">&laquo; Back to Catalog</a></p>");
        sb.append("<div class=\"box\">");
        sb.append("<h1>").append(esc(w.getTitle())).append("</h1>");
        if (!authors.isEmpty()) {
            sb.append("<p><strong>Author:</strong> ").append(esc(String.join(", ", authors))).append("</p>");
        }
        if (w.getPublisher() != null) sb.append("<p><strong>Publisher:</strong> ").append(esc(w.getPublisher())).append("</p>");
        if (w.getLanguage() != null) sb.append("<p><strong>Language:</strong> ").append(esc(w.getLanguage())).append("</p>");
        if (w.getDescription() != null && !w.getDescription().isBlank()) {
            sb.append("<p>").append(esc(w.getDescription())).append("</p>");
        }
        sb.append("<h2>Files</h2>");
        for (MediaFilesRecord mf : files) {
            long kb = Math.max(1L, mf.getSizeBytes() / 1024L);
            sb.append("<p><a class=\"btn\" href=\"/lite/download/").append(esc(mf.getId())).append("\">Download ")
                    .append(esc(mf.getFileType())).append(" (").append(kb).append(" KB)</a></p>");
        }
        sb.append("</div>");
        String csrf = SessionService.extractCookie(req, SessionService.COOKIE_CSRF);
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .body(renderEinkShell(w.getTitle() + " — Yolk E-Ink", sb.toString(), principal.username(), csrf));
    }

    @GetMapping("/download/{fileId}")
    public ResponseEntity<Resource> download(@PathVariable String fileId) {
        remoteAuthService.assertLiteEnabled();
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        var resolved = fileResolver.resolveForRead(principal, fileId);
        String mime = OpdsFeedService.mimeForFormat(resolved.file().getFileType());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mime))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(resolved.diskPath().getFileName().toString()).build().toString())
                .body(new FileSystemResource(resolved.diskPath()));
    }

    private static String renderEinkShell(String title, String body, String username, String csrf) {
        String headerNav = username != null
                ? """
                  <div class="topbar">
                    <strong>YOLK LITE</strong> | <a href="/lite/catalog">Catalog</a> | <span>%s</span>
                    <form method="post" action="/lite/logout" style="display:inline;margin-left:12px">
                      <input type="hidden" name="_csrf" value="%s"/>
                      <button type="submit" class="btn-sm">Logout</button>
                    </form>
                  </div>
                  """.formatted(esc(username), esc(csrf == null ? "" : csrf))
                : "<div class=\"topbar\"><strong>YOLK LITE (E-Ink Mode)</strong></div>";
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width,initial-scale=1"/>
                  <title>%s</title>
                  <style>
                    *{box-sizing:border-box;animation:none!important;transition:none!important;}
                    body{margin:0;padding:12px;background:#ffffff;color:#000000;font-family:Georgia,serif;font-size:18px;line-height:1.45;}
                    a{color:#000000;text-decoration:underline;}
                    .topbar{border-bottom:2px solid #000;padding-bottom:8px;margin-bottom:14px;font-family:sans-serif;font-size:15px;}
                    .box{border:2px solid #000;padding:14px;margin:14px 0;background:#fff;}
                    .err{border-width:3px;}
                    .qr{margin:12px 0;text-align:center;}
                    .code{font-family:monospace;font-size:32px;font-weight:bold;letter-spacing:6px;text-align:center;border:2px solid #000;padding:8px;margin:10px 0;}
                    input[type=text],input[type=password]{border:2px solid #000;padding:8px;font-size:18px;width:100%%;max-width:360px;background:#fff;color:#000;margin:4px 0 10px;}
                    .btn,.btn-sm{display:inline-block;border:2px solid #000;background:#fff;color:#000;font-family:sans-serif;font-weight:bold;text-decoration:none;cursor:pointer;}
                    .btn{padding:8px 14px;font-size:16px;}
                    .btn-sm{padding:3px 8px;font-size:14px;}
                    table.list{width:100%%;border-collapse:collapse;margin:12px 0;}
                    table.list th,table.list td{border:1px solid #000;padding:8px;text-align:left;}
                    .shelves{margin:10px 0;font-family:sans-serif;font-size:15px;}
                    .pager{margin:16px 0;}
                  </style>
                </head>
                <body>
                  %s
                  %s
                </body>
                </html>
                """.formatted(esc(title), headerNav, body);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
