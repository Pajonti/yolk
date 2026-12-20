package eu.pajonti.yolk.pipelines;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Series;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkSeries;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.LibrariesRecord;
import eu.pajonti.yolk.jooq.tables.records.LibraryRootsRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.TextNormalizer;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Disk File Organizer & Renamer (REQ-03-03):
 * - Unified naming templates supporting {Author}, {AuthorSort}, {Title}, {Series}, {SeriesNumber:2}, {Year}, {Publisher}, {Language}, {Format}
 * - Conditional groups { ({Year}) } and fallback syntax <{Series}|Standalone>
 * - UTF-8 byte-safe segment truncation (default 214 bytes) & Windows/POSIX illegal name sanitization
 * - Optional multi-disc audiobook flattening (Disc 1/01.mp3 -> D01_01.mp3)
 * - Scopes: WORK | AUTHOR | LIBRARY, with Preview (dry-run) and Atomic Apply.
 */
@Service
public class FileOrganizerService {

    public record OrganizeRequest(
            String scope,            // WORK | AUTHOR | LIBRARY
            String targetId,
            String template,
            Boolean flattenMultiDisc,
            Integer maxFilenameBytes
    ) {}

    public record PlannedMove(
            String workId,
            String workTitle,
            String mediaFileId,
            String currentRelPath,
            String targetRelPath,
            boolean changed,
            boolean conflict,
            String note
    ) {}

    public record OrganizePlan(
            String scope,
            String targetId,
            String template,
            int totalFiles,
            int plannedChanges,
            int conflicts,
            List<PlannedMove> items
    ) {}

    public record OrganizeApplyResult(
            String scope,
            String targetId,
            int movedCount,
            int skippedCount,
            int errorCount,
            List<PlannedMove> results
    ) {}

    private static final Pattern FALLBACK_BLOCK = Pattern.compile("<([^<>|]+)\\|([^<>]*)>");
    private static final Pattern CONDITIONAL_BLOCK = Pattern.compile("\\{([^{}]*\\{[A-Za-z0-9_:]+\\}[^{}]*)\\}");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("\\{([A-Za-z0-9_]+)(?::(\\d+))?\\}");
    private static final Pattern MULTI_DISC_DIR = Pattern.compile("(?i)^(?:disc|cd|disk)\\s*0*(\\d+)$");
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final CatalogSecurityScope securityScope;
    private final SettingsRegistry settings;
    private final AuditService audit;

    public FileOrganizerService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            CatalogSecurityScope securityScope,
            SettingsRegistry settings,
            AuditService audit
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.securityScope = securityScope;
        this.settings = settings;
        this.audit = audit;
    }

    public OrganizePlan preview(YolkPrincipal principal, OrganizeRequest request) {
        requirePermission(principal);
        ResolvedPlan resolved = buildPlan(principal, request);
        return resolved.plan();
    }

    @Transactional
    public OrganizeApplyResult apply(YolkPrincipal principal, OrganizeRequest request, String ip, String ua) {
        requirePermission(principal);
        ResolvedPlan resolved = buildPlan(principal, request);

        int moved = 0;
        int skipped = 0;
        int errors = 0;
        List<PlannedMove> finalResults = new ArrayList<>();
        String now = Instant.now().toString();

        for (MoveCandidate mc : resolved.candidates()) {
            PlannedMove pm = mc.planned();
            if (!pm.changed() || pm.conflict()) {
                skipped++;
                finalResults.add(pm);
                continue;
            }
            if (mc.policy() == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
                errors++;
                finalResults.add(new PlannedMove(pm.workId(), pm.workTitle(), pm.mediaFileId(),
                        pm.currentRelPath(), pm.targetRelPath(), false, true, "READ_ONLY library storage policy"));
                continue;
            }
            try {
                Path src = mc.rootPath().resolve(pm.currentRelPath()).normalize();
                Path dst = mc.rootPath().resolve(pm.targetRelPath()).normalize();
                if (!src.startsWith(mc.rootPath()) || !dst.startsWith(mc.rootPath())) {
                    throw new SecurityException("Path escape blocked");
                }
                if (!Files.exists(src)) {
                    errors++;
                    finalResults.add(new PlannedMove(pm.workId(), pm.workTitle(), pm.mediaFileId(),
                            pm.currentRelPath(), pm.targetRelPath(), false, true, "Source missing on disk"));
                    continue;
                }
                if (dst.getParent() != null) {
                    Files.createDirectories(dst.getParent());
                }

                if (mc.flattenMultiDisc() && Files.isDirectory(src)) {
                    moveAndFlattenMultiDiscFolder(src, dst);
                } else {
                    movePathSafely(src, dst);
                }

                pruneEmptyParents(src.getParent(), mc.rootPath());

                writeDsl.update(MediaFiles.MEDIA_FILES)
                        .set(MediaFiles.MEDIA_FILES.REL_PATH, pm.targetRelPath())
                        .set(MediaFiles.MEDIA_FILES.FILE_NAME, dst.getFileName().toString())
                        .set(MediaFiles.MEDIA_FILES.UPDATED_AT, now)
                        .where(MediaFiles.MEDIA_FILES.ID.eq(pm.mediaFileId()))
                        .execute();

                moved++;
                finalResults.add(new PlannedMove(pm.workId(), pm.workTitle(), pm.mediaFileId(),
                        pm.currentRelPath(), pm.targetRelPath(), true, false, "Moved"));
            } catch (Exception e) {
                errors++;
                finalResults.add(new PlannedMove(pm.workId(), pm.workTitle(), pm.mediaFileId(),
                        pm.currentRelPath(), pm.targetRelPath(), false, true, "Move failed: " + e.getMessage()));
            }
        }

        audit.record(AuditAction.FILES_ORGANIZED, "INFO", principal, resolved.plan().scope(), resolved.plan().targetId(), ip, ua, Map.of(
                "template", resolved.plan().template(),
                "moved", moved,
                "skipped", skipped,
                "errors", errors
        ));

        return new OrganizeApplyResult(resolved.plan().scope(), resolved.plan().targetId(), moved, skipped, errors, finalResults);
    }

    /**
     * Pure deterministic template renderer exposed for unit tests and live preview.
     */
    public String renderTemplatePath(String template, Map<String, String> vars, int maxSegmentBytes) {
        String expr = template == null || template.isBlank()
                ? "{Author}/{Title}"
                : template.trim();

        // 1. Evaluate fallback blocks <{Series}|Standalone>
        Matcher fb = FALLBACK_BLOCK.matcher(expr);
        StringBuffer fbSb = new StringBuffer();
        while (fb.find()) {
            String leftRendered = substituteTokens(fb.group(1), vars);
            String chosen = leftRendered.isBlank() ? substituteTokens(fb.group(2), vars) : leftRendered;
            fb.appendReplacement(fbSb, Matcher.quoteReplacement(chosen));
        }
        fb.appendTail(fbSb);
        expr = fbSb.toString();

        // 2. Evaluate conditional groups { ({Year}) } — keep only if every token inside resolved non-empty
        Matcher cb = CONDITIONAL_BLOCK.matcher(expr);
        StringBuffer cbSb = new StringBuffer();
        while (cb.find()) {
            String inner = cb.group(1);
            boolean allPresent = true;
            Matcher tm = TOKEN_PATTERN.matcher(inner);
            int tokenCount = 0;
            while (tm.find()) {
                tokenCount++;
                String resolvedVal = resolveToken(tm.group(1), tm.group(2), vars);
                if (resolvedVal.isBlank()) {
                    allPresent = false;
                    break;
                }
            }
            String replacement = (tokenCount > 0 && allPresent) ? substituteTokens(inner, vars) : "";
            cb.appendReplacement(cbSb, Matcher.quoteReplacement(replacement));
        }
        cb.appendTail(cbSb);
        expr = cbSb.toString();

        // 3. Substitute remaining tokens
        expr = substituteTokens(expr, vars);

        // 4. Sanitize and UTF-8 byte-truncate every path segment
        String[] rawSegments = expr.replace('\\', '/').split("/");
        List<String> cleanSegments = new ArrayList<>();
        int safeMax = Math.max(32, Math.min(240, maxSegmentBytes));
        for (String seg : rawSegments) {
            String sanitized = sanitizeSegment(seg, safeMax);
            if (!sanitized.isEmpty()) {
                cleanSegments.add(sanitized);
            }
        }
        if (cleanSegments.isEmpty()) {
            cleanSegments.add("Untitled");
        }
        return String.join("/", cleanSegments);
    }

    private record MoveCandidate(
            PlannedMove planned,
            Path rootPath,
            HardlinkSafeWriter.StoragePolicy policy,
            boolean flattenMultiDisc
    ) {}

    private record ResolvedPlan(OrganizePlan plan, List<MoveCandidate> candidates) {}

    private ResolvedPlan buildPlan(YolkPrincipal principal, OrganizeRequest request) {
        if (request == null || request.targetId() == null || request.targetId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "targetId is required");
        }
        String scope = request.scope() == null || request.scope().isBlank()
                ? "WORK"
                : request.scope().trim().toUpperCase(Locale.ROOT);
        String template = request.template() != null && !request.template().isBlank()
                ? request.template().trim()
                : settings.getString("organize.default_template");
        boolean flatten = request.flattenMultiDisc() != null
                ? request.flattenMultiDisc()
                : settings.getBoolean("organize.flatten_multi_disc");
        int maxBytes = request.maxFilenameBytes() != null
                ? request.maxFilenameBytes()
                : settings.getInt("organize.max_filename_bytes");

        Condition scopeCond = switch (scope) {
            case "WORK" -> Works.WORKS.ID.eq(request.targetId());
            case "LIBRARY" -> Works.WORKS.LIBRARY_ID.eq(request.targetId());
            case "AUTHOR" -> Works.WORKS.ID.in(
                    readDsl.select(WorkContributors.WORK_CONTRIBUTORS.WORK_ID)
                            .from(WorkContributors.WORK_CONTRIBUTORS)
                            .where(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID.eq(request.targetId()))
            );
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported scope: " + scope);
        };

        List<WorksRecord> works = readDsl.selectFrom(Works.WORKS)
                .where(scopeCond.and(securityScope.visibleWorksCondition(principal)))
                .orderBy(Works.WORKS.SORT_TITLE.asc())
                .fetch();

        Map<String, LibrariesRecord> libCache = new HashMap<>();
        Map<String, LibraryRootsRecord> rootCache = new HashMap<>();
        Set<String> claimedTargets = new HashSet<>();

        List<PlannedMove> items = new ArrayList<>();
        List<MoveCandidate> candidates = new ArrayList<>();
        int changes = 0;
        int conflicts = 0;

        for (WorksRecord work : works) {
            if (work.getLibraryRootId() == null) continue;
            LibrariesRecord lib = libCache.computeIfAbsent(work.getLibraryId(), id ->
                    readDsl.selectFrom(Libraries.LIBRARIES).where(Libraries.LIBRARIES.ID.eq(id)).fetchOne());
            LibraryRootsRecord root = rootCache.computeIfAbsent(work.getLibraryRootId(), id ->
                    readDsl.selectFrom(LibraryRoots.LIBRARY_ROOTS).where(LibraryRoots.LIBRARY_ROOTS.ID.eq(id)).fetchOne());
            if (lib == null || root == null) continue;

            HardlinkSafeWriter.StoragePolicy policy = parsePolicy(lib.getStoragePolicy());
            Path rootPath = Path.of(root.getPath()).toAbsolutePath().normalize();
            String effectiveTemplate = (request.template() == null || request.template().isBlank())
                    && lib.getFileNamingPattern() != null && !lib.getFileNamingPattern().isBlank()
                    ? lib.getFileNamingPattern()
                    : template;

            Map<String, String> vars = buildTemplateVars(work);
            List<MediaFilesRecord> files = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(work.getId()).and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0)))
                    .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.FILE_TYPE.asc())
                    .fetch();

            for (MediaFilesRecord mf : files) {
                vars.put("Format", mf.getFileType() != null ? mf.getFileType() : "");
                boolean isFolder = mf.getIsFolderBased() != null && mf.getIsFolderBased() == 1;
                String renderedBase = renderTemplatePath(effectiveTemplate, vars, maxBytes);
                String targetRel;
                if (isFolder) {
                    targetRel = renderedBase;
                } else {
                    String ext = mf.getExtension() != null && !mf.getExtension().isBlank()
                            ? mf.getExtension().toLowerCase(Locale.ROOT)
                            : extractExtension(mf.getFileName());
                    if (!ext.isEmpty() && !ext.startsWith(".")) {
                        ext = "." + ext;
                    }
                    // Ensure final segment + extension respects UTF-8 byte ceiling
                    int slash = renderedBase.lastIndexOf('/');
                    String dir = slash >= 0 ? renderedBase.substring(0, slash) : "";
                    String baseName = slash >= 0 ? renderedBase.substring(slash + 1) : renderedBase;
                    int extBytes = ext.getBytes(StandardCharsets.UTF_8).length;
                    String trimmedBase = truncateUtf8Bytes(baseName, Math.max(16, maxBytes - extBytes));
                    targetRel = dir.isEmpty() ? trimmedBase + ext : dir + "/" + trimmedBase + ext;
                }

                String currentRel = mf.getRelPath().replace('\\', '/');
                boolean changed = !currentRel.equals(targetRel);
                String claimKey = root.getId() + "::" + targetRel.toLowerCase(Locale.ROOT);
                boolean conflict = false;
                String note = changed ? "Will move" : "Already organized";

                if (policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY && changed) {
                    conflict = true;
                    note = "Library storage policy is READ_ONLY";
                } else if (changed && !claimedTargets.add(claimKey)) {
                    conflict = true;
                    note = "Target path collision with another item in this plan";
                } else if (changed) {
                    Path dst = rootPath.resolve(targetRel).normalize();
                    if (!dst.startsWith(rootPath)) {
                        conflict = true;
                        note = "Resolved path outside library root";
                    } else if (Files.exists(dst) && !dst.equals(rootPath.resolve(currentRel).normalize())) {
                        conflict = true;
                        note = "Target path already exists on disk";
                    }
                } else {
                    claimedTargets.add(claimKey);
                }

                if (changed && !conflict) changes++;
                if (conflict) conflicts++;

                PlannedMove pm = new PlannedMove(work.getId(), work.getTitle(), mf.getId(), currentRel, targetRel, changed, conflict, note);
                items.add(pm);
                candidates.add(new MoveCandidate(pm, rootPath, policy, flatten));
            }
        }

        OrganizePlan plan = new OrganizePlan(scope, request.targetId(), template, items.size(), changes, conflicts, items);
        return new ResolvedPlan(plan, candidates);
    }

    private Map<String, String> buildTemplateVars(WorksRecord work) {
        Map<String, String> vars = new HashMap<>();
        var authors = readDsl.select(Contributors.CONTRIBUTORS.NAME, Contributors.CONTRIBUTORS.SORT_NAME)
                .from(WorkContributors.WORK_CONTRIBUTORS)
                .join(Contributors.CONTRIBUTORS).on(Contributors.CONTRIBUTORS.ID.eq(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID))
                .where(WorkContributors.WORK_CONTRIBUTORS.WORK_ID.eq(work.getId())
                        .and(WorkContributors.WORK_CONTRIBUTORS.ROLE.eq("AUTHOR")))
                .orderBy(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER.asc())
                .fetch();

        String primaryAuthor = authors.isEmpty() ? "Unknown Author" : authors.getFirst().value1();
        String authorSort = authors.isEmpty() ? "Unknown Author" : authors.getFirst().value2();
        String allAuthors = authors.isEmpty() ? "Unknown Author" : String.join(", ", authors.map(r -> r.value1()));

        var seriesRow = readDsl.select(Series.SERIES.TITLE, WorkSeries.WORK_SERIES.POSITION_STR, WorkSeries.WORK_SERIES.POSITION_NUM)
                .from(WorkSeries.WORK_SERIES)
                .join(Series.SERIES).on(Series.SERIES.ID.eq(WorkSeries.WORK_SERIES.SERIES_ID))
                .where(WorkSeries.WORK_SERIES.WORK_ID.eq(work.getId()))
                .limit(1)
                .fetchOne();

        String seriesTitle = seriesRow != null ? seriesRow.value1() : "";
        String seriesPos = "";
        if (seriesRow != null) {
            if (seriesRow.value2() != null && !seriesRow.value2().isBlank()) {
                seriesPos = seriesRow.value2();
            } else if (seriesRow.value3() != null) {
                double d = seriesRow.value3();
                seriesPos = (d == Math.floor(d)) ? String.valueOf((long) d) : String.valueOf(d);
            }
        }

        vars.put("Author", primaryAuthor);
        vars.put("AuthorSort", authorSort);
        vars.put("Authors", allAuthors);
        vars.put("Title", work.getTitle() != null ? work.getTitle() : "Untitled");
        vars.put("SortTitle", work.getSortTitle() != null ? work.getSortTitle() : "Untitled");
        vars.put("Subtitle", work.getSubtitle() != null ? work.getSubtitle() : "");
        vars.put("Series", seriesTitle);
        vars.put("SeriesNumber", seriesPos);
        vars.put("Year", work.getPublishedYear() != null ? String.valueOf(work.getPublishedYear()) : "");
        vars.put("Publisher", work.getPublisher() != null ? work.getPublisher() : "");
        vars.put("Language", work.getLanguage() != null ? work.getLanguage() : "");
        vars.put("MediaMode", work.getMediaMode() != null ? work.getMediaMode() : "EBOOK");
        vars.put("WorkId", work.getId());
        return vars;
    }

    private String substituteTokens(String input, Map<String, String> vars) {
        Matcher m = TOKEN_PATTERN.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String replacement = resolveToken(m.group(1), m.group(2), vars);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String resolveToken(String key, String padArg, Map<String, String> vars) {
        String val = vars.getOrDefault(key, "");
        if (val == null || val.isBlank()) {
            return "";
        }
        if (padArg != null && !padArg.isBlank()) {
            try {
                int pad = Math.min(8, Integer.parseInt(padArg));
                if (val.matches("^\\d+$")) {
                    return String.format("%0" + pad + "d", Long.parseLong(val));
                }
                if (val.matches("^\\d+\\.\\d+$")) {
                    int dot = val.indexOf('.');
                    String intPart = String.format("%0" + pad + "d", Long.parseLong(val.substring(0, dot)));
                    return intPart + val.substring(dot);
                }
            } catch (NumberFormatException ignored) {
                // Keep raw value
            }
        }
        return val;
    }

    private String sanitizeSegment(String raw, int maxBytes) {
        String s = TextNormalizer.toCanonicalNfc(raw == null ? "" : raw)
                .replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "_")
                .replaceAll("\\s+", " ")
                .replaceAll("^[\\s._-]+|[\\s._-]+$", "")
                .trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) {
            return "";
        }
        String upper = s.toUpperCase(Locale.ROOT);
        if (WINDOWS_RESERVED.contains(upper)) {
            s = "_" + s;
        }
        return truncateUtf8Bytes(s, maxBytes);
    }

    public static String truncateUtf8Bytes(String input, int maxBytes) {
        if (input == null) return "";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return input;
        }
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            int chBytes = ch.getBytes(StandardCharsets.UTF_8).length;
            if (used + chBytes > maxBytes) {
                break;
            }
            sb.append(ch);
            used += chBytes;
            i += Character.charCount(cp);
        }
        return sb.toString().trim();
    }

    private void movePathSafely(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(src, dst);
        }
    }

    private void moveAndFlattenMultiDiscFolder(Path srcDir, Path dstDir) throws IOException {
        Files.createDirectories(dstDir);
        try (var stream = Files.list(srcDir)) {
            for (Path child : stream.toList()) {
                if (Files.isDirectory(child)) {
                    Matcher dm = MULTI_DISC_DIR.matcher(child.getFileName().toString().trim());
                    if (dm.matches()) {
                        int discNum = Integer.parseInt(dm.group(1));
                        String prefix = String.format("D%02d_", discNum);
                        try (var inner = Files.list(child)) {
                            for (Path track : inner.toList()) {
                                if (Files.isRegularFile(track)) {
                                    movePathSafely(track, dstDir.resolve(prefix + track.getFileName().toString()));
                                }
                            }
                        }
                        Files.deleteIfExists(child);
                        continue;
                    }
                }
                movePathSafely(child, dstDir.resolve(child.getFileName().toString()));
            }
        }
        Files.deleteIfExists(srcDir);
    }

    private void pruneEmptyParents(Path dir, Path stopRoot) {
        Path current = dir;
        while (current != null && !current.equals(stopRoot) && current.startsWith(stopRoot)) {
            try (var stream = Files.list(current)) {
                if (stream.findAny().isPresent()) {
                    break;
                }
            } catch (IOException e) {
                break;
            }
            try {
                Files.deleteIfExists(current);
            } catch (IOException e) {
                break;
            }
            current = current.getParent();
        }
    }

    private String extractExtension(String fileName) {
        if (fileName == null) return "";
        int idx = fileName.lastIndexOf('.');
        return idx >= 0 ? fileName.substring(idx) : "";
    }

    private HardlinkSafeWriter.StoragePolicy parsePolicy(String raw) {
        if (raw == null) return HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE;
        try {
            return HardlinkSafeWriter.StoragePolicy.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return HardlinkSafeWriter.StoragePolicy.SAFE_COPY_ON_WRITE;
        }
    }

    private void requirePermission(YolkPrincipal principal) {
        if (principal == null || !principal.has(Permission.CAN_ORGANIZE_FILES)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_ORGANIZE_FILES permission");
        }
    }
}
