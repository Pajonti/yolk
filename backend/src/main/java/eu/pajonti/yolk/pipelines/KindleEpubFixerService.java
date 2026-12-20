package eu.pajonti.yolk.pipelines;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.ConversionJobs;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Clean-room pure-Java Kindle EPUB Fixer 2.0 (REQ-03-04):
 * - Enforces UTF-8 XML encoding on XHTML/OPF/NCX documents
 * - Fixes invalid/empty & duplicate body/element IDs that break Kindle Send-to-Kindle
 * - Deduplicates repeated XML declarations & duplicate ZIP / container.xml entries
 * - Normalizes <dc:language> tags to Kindle-accepted BCP-47/ISO-639-1 codes
 * - Strips broken <img> tags pointing to missing archive assets
 * - Optional font stripping, JavaScript removal and Amazon ASIN identifier cleanup
 * - Strictly enforces ADR-03 SAFE_COPY_ON_WRITE and preserves old partialMD5 rows in file_checksums.
 */
@Service
public class KindleEpubFixerService {

    private static final Logger log = LoggerFactory.getLogger(KindleEpubFixerService.class);

    public record FixOptions(
            Boolean stripEmbeddedFonts,
            Boolean removeJavascript,
            Boolean stripAmazonIdentifiers,
            Boolean keepBackup
    ) {}

    public record FixResult(
            String jobId,
            String workId,
            String mediaFileId,
            boolean modified,
            boolean brokeHardlink,
            String backupPath,
            String partialMd5Before,
            String partialMd5After,
            int utf8FixedCount,
            int bodyIdFixedCount,
            int duplicateEntriesRemoved,
            int languageNormalizedCount,
            int brokenImagesRemoved,
            int fontsStrippedCount,
            int scriptsRemovedCount,
            int amazonIdsRemovedCount,
            List<String> notes
    ) {}

    private static final Pattern XML_DECL = Pattern.compile("<\\?xml\\s+[^>]*\\?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMPTY_BODY_ID = Pattern.compile("(<body\\b[^>]*?)\\s+id\\s*=\\s*[\"']\\s*[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern INVALID_BODY_ID = Pattern.compile("(<body\\b[^>]*?)\\s+id\\s*=\\s*[\"']([^a-zA-Z_][^\"']*)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern DC_LANGUAGE = Pattern.compile("(<dc:language\\b[^>]*>)([^<]*)(</dc:language>)", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG_TAG = Pattern.compile("<img\\b[^>]*?/?>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SRC_ATTR = Pattern.compile("\\bsrc\\s*=\\s*[\"']([^\"']*)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCRIPT_TAG = Pattern.compile("<script\\b[^>]*>.*?</script>|<script\\b[^>]*/>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern INLINE_JS_HANDLER = Pattern.compile("\\s+on[a-z]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*')", Pattern.CASE_INSENSITIVE);
    private static final Pattern FONT_FACE_CSS = Pattern.compile("@font-face\\s*\\{[^}]*\\}", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern OPF_FONT_ITEM = Pattern.compile("<item\\b[^>]*?(?:font|\\.ttf|\\.otf|\\.woff)[^>]*?/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPF_AMAZON_ID = Pattern.compile("<dc:identifier\\b[^>]*(?:asin|amazon|mobi-asin)[^>]*>.*?</dc:identifier>|<meta\\b[^>]*(?:asin|mobi-asin)[^>]*?/?>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ROOTFILE_TAG = Pattern.compile("<rootfile\\b[^>]*?/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ID_ATTR = Pattern.compile("\\bid\\s*=\\s*[\"']([^\"']+)[\"']");

    private static final Map<String, String> LANGUAGE_MAP = Map.ofEntries(
            Map.entry("fre", "fr"), Map.entry("fra", "fr"), Map.entry("french", "fr"), Map.entry("français", "fr"),
            Map.entry("eng", "en"), Map.entry("english", "en"),
            Map.entry("ger", "de"), Map.entry("deu", "de"), Map.entry("german", "de"), Map.entry("deutsch", "de"),
            Map.entry("spa", "es"), Map.entry("spanish", "es"), Map.entry("español", "es"),
            Map.entry("ita", "it"), Map.entry("italian", "it"), Map.entry("italiano", "it"),
            Map.entry("por", "pt"), Map.entry("portuguese", "pt"),
            Map.entry("dut", "nl"), Map.entry("nld", "nl"), Map.entry("dutch", "nl"),
            Map.entry("jpn", "ja"), Map.entry("japanese", "ja"),
            Map.entry("chi", "zh"), Map.entry("zho", "zh"), Map.entry("chinese", "zh"),
            Map.entry("rus", "ru"), Map.entry("russian", "ru"),
            Map.entry("pol", "pl"), Map.entry("polish", "pl"),
            Map.entry("und", "en"), Map.entry("unknown", "en")
    );

    private final DSLContext writeDsl;
    private final ReaderFileResolver fileResolver;
    private final SettingsRegistry settings;
    private final YolkProperties properties;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    public KindleEpubFixerService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            ReaderFileResolver fileResolver,
            SettingsRegistry settings,
            YolkProperties properties,
            AuditService audit,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.fileResolver = fileResolver;
        this.settings = settings;
        this.properties = properties;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public FixResult fixMediaFile(YolkPrincipal principal, String mediaFileId, FixOptions rawOptions, String ip, String ua) {
        if (principal != null && !principal.has(Permission.CAN_RUN_TOOLS) && !principal.has(Permission.CAN_EDIT_METADATA)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_RUN_TOOLS permission");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = principal != null
                ? fileResolver.resolveForRead(principal, mediaFileId)
                : resolveInternalSystem(mediaFileId);
        return executeFix(resolved, principal, rawOptions, ip, ua);
    }

    public FixResult fixMediaFileInternal(String mediaFileId, FixOptions rawOptions) {
        ReaderFileResolver.ResolvedMediaFile resolved = resolveInternalSystem(mediaFileId);
        return executeFix(resolved, null, rawOptions, null, null);
    }

    private FixResult executeFix(
            ReaderFileResolver.ResolvedMediaFile resolved,
            YolkPrincipal principal,
            FixOptions rawOptions,
            String ip,
            String ua
    ) {
        MediaFilesRecord mf = resolved.file();
        String fmt = mf.getFileType() == null ? "" : mf.getFileType().toUpperCase(Locale.ROOT);
        if (!"EPUB".equals(fmt) && !"KEPUB".equals(fmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Kindle EPUB Fixer only supports EPUB/KEPUB files (got " + fmt + ")");
        }

        HardlinkSafeWriter.StoragePolicy policy = fileResolver.storagePolicy(resolved.library());
        if (policy == HardlinkSafeWriter.StoragePolicy.READ_ONLY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Library storage policy is READ_ONLY; refusing to modify EPUB");
        }

        boolean stripFonts = rawOptions != null && rawOptions.stripEmbeddedFonts() != null
                ? rawOptions.stripEmbeddedFonts()
                : settings.getBoolean("fixer.strip_embedded_fonts");
        boolean removeJs = rawOptions != null && rawOptions.removeJavascript() != null
                ? rawOptions.removeJavascript()
                : settings.getBoolean("fixer.remove_javascript");
        boolean stripAmazon = rawOptions != null && rawOptions.stripAmazonIdentifiers() != null
                ? rawOptions.stripAmazonIdentifiers()
                : settings.getBoolean("fixer.strip_amazon_identifiers");
        boolean keepBackup = rawOptions != null && rawOptions.keepBackup() != null
                ? rawOptions.keepBackup()
                : settings.getBoolean("convert.keep_backup");

        String jobId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        Path diskPath = resolved.diskPath();

        try {
            String md5Before = KoReaderPartialMd5.computePartialMd5(diskPath);
            String shaBefore = KoReaderPartialMd5.computeSha256(diskPath);
            ensureChecksumRecorded(mf.getId(), mf.getWorkId(), "KOREADER_MD5", md5Before, now);
            ensureChecksumRecorded(mf.getId(), mf.getWorkId(), "SHA256", shaBefore, now);

            // Read archive entries while deduplicating duplicate zip entry names
            Map<String, byte[]> entries = new LinkedHashMap<>();
            int duplicateEntriesRemoved = 0;
            try (ZipFile zip = new ZipFile(diskPath.toFile())) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry entry = en.nextElement();
                    if (entry.isDirectory()) {
                        continue;
                    }
                    String normalizedName = normalizeZipEntryName(entry.getName());
                    if (entries.containsKey(normalizedName)) {
                        duplicateEntriesRemoved++;
                        continue;
                    }
                    entries.put(normalizedName, zip.getInputStream(entry).readAllBytes());
                }
            }

            Set<String> allPathsLower = new HashSet<>();
            for (String name : entries.keySet()) {
                allPathsLower.add(name.toLowerCase(Locale.ROOT));
            }

            int utf8Fixed = 0;
            int bodyIdFixed = 0;
            int langNormalized = 0;
            int brokenImgsRemoved = 0;
            int fontsStripped = 0;
            int scriptsRemoved = 0;
            int amazonIdsRemoved = 0;
            List<String> notes = new ArrayList<>();

            Map<String, byte[]> outEntries = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String name = e.getKey();
                String lower = name.toLowerCase(Locale.ROOT);
                byte[] raw = e.getValue();

                if ("mimetype".equals(lower)) {
                    outEntries.put("mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
                    continue;
                }
                if (stripFonts && isFontFile(lower)) {
                    fontsStripped++;
                    continue;
                }
                if (removeJs && lower.endsWith(".js")) {
                    scriptsRemoved++;
                    continue;
                }

                if (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) {
                    DecodedText decoded = decodeText(raw);
                    String text = decoded.text();
                    boolean changed = !decoded.wasValidUtf8();
                    if (!decoded.wasValidUtf8()) {
                        utf8Fixed++;
                    }
                    String withXml = ensureUtf8XmlDeclaration(text);
                    if (!withXml.equals(text)) {
                        text = withXml;
                        utf8Fixed++;
                        changed = true;
                    }

                    // Fix empty or invalid <body id="...">
                    String bodyFixed = fixBodyAndDuplicateIds(text);
                    if (!bodyFixed.equals(text)) {
                        text = bodyFixed;
                        bodyIdFixed++;
                        changed = true;
                    }

                    // Strip broken <img> tags pointing to missing archive images
                    ImgCleanResult imgClean = removeBrokenImages(text, name, allPathsLower);
                    if (imgClean.removedCount() > 0) {
                        text = imgClean.html();
                        brokenImgsRemoved += imgClean.removedCount();
                        changed = true;
                    }

                    if (removeJs) {
                        String noScript = stripJavaScript(text);
                        if (!noScript.equals(text)) {
                            text = noScript;
                            scriptsRemoved++;
                            changed = true;
                        }
                    }

                    outEntries.put(name, changed ? text.getBytes(StandardCharsets.UTF_8) : raw);
                } else if (lower.endsWith(".opf")) {
                    DecodedText decoded = decodeText(raw);
                    String text = decoded.text();
                    boolean changed = !decoded.wasValidUtf8();
                    if (!decoded.wasValidUtf8()) {
                        utf8Fixed++;
                    }
                    String withXml = ensureUtf8XmlDeclaration(text);
                    if (!withXml.equals(text)) {
                        text = withXml;
                        utf8Fixed++;
                        changed = true;
                    }

                    // Normalize <dc:language>
                    Matcher lm = DC_LANGUAGE.matcher(text);
                    StringBuffer lsb = new StringBuffer();
                    boolean langFound = false;
                    while (lm.find()) {
                        langFound = true;
                        String current = lm.group(2) == null ? "" : lm.group(2).trim();
                        String normalized = normalizeLanguage(current);
                        if (!normalized.equals(current)) {
                            langNormalized++;
                            changed = true;
                        }
                        lm.appendReplacement(lsb, Matcher.quoteReplacement(lm.group(1) + normalized + lm.group(3)));
                    }
                    lm.appendTail(lsb);
                    text = lsb.toString();
                    if (!langFound && text.contains("</metadata>")) {
                        text = text.replace("</metadata>", "  <dc:language>en</dc:language>\n</metadata>");
                        langNormalized++;
                        changed = true;
                    }

                    if (stripFonts) {
                        String stripped = OPF_FONT_ITEM.matcher(text).replaceAll("");
                        if (!stripped.equals(text)) {
                            text = stripped;
                            changed = true;
                        }
                    }
                    if (stripAmazon) {
                        Matcher am = OPF_AMAZON_ID.matcher(text);
                        int removedHere = 0;
                        while (am.find()) {
                            removedHere++;
                        }
                        if (removedHere > 0) {
                            text = OPF_AMAZON_ID.matcher(text).replaceAll("");
                            amazonIdsRemoved += removedHere;
                            changed = true;
                        }
                    }
                    outEntries.put(name, changed ? text.getBytes(StandardCharsets.UTF_8) : raw);
                } else if (lower.equals("meta-inf/container.xml")) {
                    DecodedText decoded = decodeText(raw);
                    String text = ensureUtf8XmlDeclaration(decoded.text());
                    String deduped = deduplicateRootfiles(text);
                    if (!deduped.equals(text)) {
                        duplicateEntriesRemoved++;
                        text = deduped;
                    }
                    outEntries.put(name, text.getBytes(StandardCharsets.UTF_8));
                } else if (lower.endsWith(".css") && stripFonts) {
                    DecodedText decoded = decodeText(raw);
                    String stripped = FONT_FACE_CSS.matcher(decoded.text()).replaceAll("");
                    outEntries.put(name, stripped.getBytes(StandardCharsets.UTF_8));
                } else if (lower.endsWith(".ncx") || lower.endsWith(".xml")) {
                    DecodedText decoded = decodeText(raw);
                    String text = ensureUtf8XmlDeclaration(decoded.text());
                    if (!decoded.wasValidUtf8() || !text.equals(decoded.text())) {
                        utf8Fixed++;
                    }
                    outEntries.put(name, text.getBytes(StandardCharsets.UTF_8));
                } else {
                    outEntries.put(name, raw);
                }
            }

            if (!outEntries.containsKey("mimetype")) {
                outEntries.put("mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
                notes.add("Added missing EPUB OCF mimetype entry");
            }

            int totalFixes = utf8Fixed + bodyIdFixed + duplicateEntriesRemoved + langNormalized
                    + brokenImgsRemoved + fontsStripped + scriptsRemoved + amazonIdsRemoved;
            boolean modified = totalFixes > 0 || !notes.isEmpty();

            String backupPathStr = null;
            boolean brokeHardlink = false;
            String md5After = md5Before;

            if (modified) {
                if (keepBackup) {
                    Path backupDir = properties.backupsPath().resolve("pipelines").resolve(mf.getWorkId());
                    Files.createDirectories(backupDir);
                    Path backupFile = backupDir.resolve(diskPath.getFileName() + "." + System.currentTimeMillis() + ".bak");
                    Files.copy(diskPath, backupFile, StandardCopyOption.REPLACE_EXISTING);
                    backupPathStr = backupFile.toString();
                }

                byte[] fixedZipBytes = buildEpubZip(outEntries);
                HardlinkSafeWriter.WriteResult wr = HardlinkSafeWriter.writeSafely(
                        diskPath,
                        policy,
                        tmp -> Files.write(tmp, fixedZipBytes)
                );
                brokeHardlink = wr.brokeHardlink();
                md5After = KoReaderPartialMd5.computePartialMd5(diskPath);
                String shaAfter = KoReaderPartialMd5.computeSha256(diskPath);
                String afterNow = Instant.now().toString();

                writeDsl.update(MediaFiles.MEDIA_FILES)
                        .set(MediaFiles.MEDIA_FILES.SIZE_BYTES, wr.sizeBytes())
                        .set(MediaFiles.MEDIA_FILES.INODE, wr.inode())
                        .set(MediaFiles.MEDIA_FILES.MTIME_MS, wr.mtimeMs())
                        .set(MediaFiles.MEDIA_FILES.UPDATED_AT, afterNow)
                        .where(MediaFiles.MEDIA_FILES.ID.eq(mf.getId()))
                        .execute();

                // Append new checksums while keeping ALL historical partialMD5 rows for KOReader continuity
                ensureChecksumRecorded(mf.getId(), mf.getWorkId(), "KOREADER_MD5", md5After, afterNow);
                ensureChecksumRecorded(mf.getId(), mf.getWorkId(), "SHA256", shaAfter, afterNow);
            } else {
                notes.add("EPUB already clean — no modifications required");
            }

            if (utf8Fixed > 0) notes.add("Normalized UTF-8 / XML headers on " + utf8Fixed + " document(s)");
            if (bodyIdFixed > 0) notes.add("Fixed body/duplicate IDs on " + bodyIdFixed + " document(s)");
            if (duplicateEntriesRemoved > 0) notes.add("Removed " + duplicateEntriesRemoved + " duplicate archive/container entries");
            if (langNormalized > 0) notes.add("Normalized " + langNormalized + " <dc:language> declaration(s)");
            if (brokenImgsRemoved > 0) notes.add("Removed " + brokenImgsRemoved + " broken <img> reference(s)");
            if (fontsStripped > 0) notes.add("Stripped " + fontsStripped + " embedded font file(s)");
            if (scriptsRemoved > 0) notes.add("Removed " + scriptsRemoved + " JavaScript block(s)/file(s)");
            if (amazonIdsRemoved > 0) notes.add("Stripped " + amazonIdsRemoved + " Amazon identifier(s)");

            String finishedAt = Instant.now().toString();
            writeDsl.insertInto(ConversionJobs.CONVERSION_JOBS)
                    .set(ConversionJobs.CONVERSION_JOBS.ID, jobId)
                    .set(ConversionJobs.CONVERSION_JOBS.JOB_TYPE, "EPUB_FIXER")
                    .set(ConversionJobs.CONVERSION_JOBS.WORK_ID, mf.getWorkId())
                    .set(ConversionJobs.CONVERSION_JOBS.MEDIA_FILE_ID, mf.getId())
                    .set(ConversionJobs.CONVERSION_JOBS.SOURCE_FORMAT, fmt)
                    .set(ConversionJobs.CONVERSION_JOBS.TARGET_FORMAT, fmt)
                    .set(ConversionJobs.CONVERSION_JOBS.STATUS, "COMPLETED")
                    .set(ConversionJobs.CONVERSION_JOBS.PROGRESS_PERCENT, 100)
                    .set(ConversionJobs.CONVERSION_JOBS.OPTIONS_JSON, writeJson(Map.of(
                            "stripEmbeddedFonts", stripFonts,
                            "removeJavascript", removeJs,
                            "stripAmazonIdentifiers", stripAmazon,
                            "keepBackup", keepBackup
                    )))
                    .set(ConversionJobs.CONVERSION_JOBS.OUTPUT_MEDIA_FILE_ID, mf.getId())
                    .set(ConversionJobs.CONVERSION_JOBS.OUTPUT_PATH, diskPath.toString())
                    .set(ConversionJobs.CONVERSION_JOBS.BACKUP_PATH, backupPathStr)
                    .set(ConversionJobs.CONVERSION_JOBS.LOG_OUTPUT, String.join("\n", notes))
                    .set(ConversionJobs.CONVERSION_JOBS.TRIGGERED_BY_USER_ID, principal != null ? principal.userId() : null)
                    .set(ConversionJobs.CONVERSION_JOBS.RUN_AFTER, now)
                    .set(ConversionJobs.CONVERSION_JOBS.STARTED_AT, now)
                    .set(ConversionJobs.CONVERSION_JOBS.FINISHED_AT, finishedAt)
                    .set(ConversionJobs.CONVERSION_JOBS.CREATED_AT, now)
                    .set(ConversionJobs.CONVERSION_JOBS.UPDATED_AT, finishedAt)
                    .execute();

            audit.record(AuditAction.EPUB_FIXED, "INFO", principal, "MEDIA_FILE", mf.getId(), ip, ua, Map.of(
                    "workId", mf.getWorkId(),
                    "modified", modified,
                    "brokeHardlink", brokeHardlink,
                    "totalFixes", totalFixes
            ));

            return new FixResult(
                    jobId, mf.getWorkId(), mf.getId(), modified, brokeHardlink, backupPathStr,
                    md5Before, md5After, utf8Fixed, bodyIdFixed, duplicateEntriesRemoved,
                    langNormalized, brokenImgsRemoved, fontsStripped, scriptsRemoved, amazonIdsRemoved, notes
            );
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception e) {
            log.warn("Kindle EPUB Fixer failed for mediaFile {}: {}", mf.getId(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "EPUB Fixer failed: " + e.getMessage());
        }
    }

    private ReaderFileResolver.ResolvedMediaFile resolveInternalSystem(String mediaFileId) {
        MediaFilesRecord mf = writeDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.ID.eq(mediaFileId))
                .fetchOne();
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Media file not found");
        }
        var work = writeDsl.selectFrom(eu.pajonti.yolk.jooq.tables.Works.WORKS)
                .where(eu.pajonti.yolk.jooq.tables.Works.WORKS.ID.eq(mf.getWorkId()))
                .fetchOne();
        var lib = writeDsl.selectFrom(eu.pajonti.yolk.jooq.tables.Libraries.LIBRARIES)
                .where(eu.pajonti.yolk.jooq.tables.Libraries.LIBRARIES.ID.eq(work.getLibraryId()))
                .fetchOne();
        var root = writeDsl.selectFrom(eu.pajonti.yolk.jooq.tables.LibraryRoots.LIBRARY_ROOTS)
                .where(eu.pajonti.yolk.jooq.tables.LibraryRoots.LIBRARY_ROOTS.ID.eq(work.getLibraryRootId()))
                .fetchOne();
        Path disk = Path.of(root.getPath()).toAbsolutePath().normalize().resolve(mf.getRelPath()).normalize();
        return new ReaderFileResolver.ResolvedMediaFile(mf, work, lib, disk);
    }

    private void ensureChecksumRecorded(String mediaFileId, String workId, String algo, String checksum, String now) {
        if (checksum == null || checksum.isBlank()) {
            return;
        }
        boolean exists = writeDsl.fetchExists(
                FileChecksums.FILE_CHECKSUMS,
                FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId)
                        .and(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq(algo))
                        .and(FileChecksums.FILE_CHECKSUMS.CHECKSUM.eq(checksum))
        );
        if (!exists) {
            writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                    .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                    .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, mediaFileId)
                    .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, workId)
                    .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, algo)
                    .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, checksum)
                    .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, now)
                    .execute();
        }
    }

    private byte[] buildEpubZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            byte[] mimetype = entries.getOrDefault("mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            ZipEntry mtEntry = new ZipEntry("mimetype");
            mtEntry.setMethod(ZipEntry.STORED);
            mtEntry.setSize(mimetype.length);
            mtEntry.setCompressedSize(mimetype.length);
            CRC32 crc = new CRC32();
            crc.update(mimetype);
            mtEntry.setCrc(crc.getValue());
            zos.putNextEntry(mtEntry);
            zos.write(mimetype);
            zos.closeEntry();

            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if ("mimetype".equals(e.getKey())) {
                    continue;
                }
                ZipEntry ze = new ZipEntry(e.getKey());
                zos.putNextEntry(ze);
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private record DecodedText(String text, boolean wasValidUtf8) {}

    private DecodedText decodeText(byte[] raw) {
        int offset = 0;
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            offset = 3; // strip UTF-8 BOM
        }
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            String s = dec.decode(ByteBuffer.wrap(raw, offset, raw.length - offset)).toString();
            return new DecodedText(s, offset == 0);
        } catch (CharacterCodingException e) {
            // Fallback Windows-1252 -> UTF-8
            return new DecodedText(new String(raw, Charset.forName("windows-1252")), false);
        }
    }

    private String ensureUtf8XmlDeclaration(String text) {
        String trimmed = text.stripLeading();
        Matcher m = XML_DECL.matcher(trimmed);
        int count = 0;
        while (m.find()) {
            count++;
        }
        String withoutDecls = XML_DECL.matcher(trimmed).replaceAll("").stripLeading();
        if (count == 1 && trimmed.startsWith("<?xml") && trimmed.toLowerCase(Locale.ROOT).startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>")) {
            return trimmed;
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" + withoutDecls;
    }

    private String fixBodyAndDuplicateIds(String xhtml) {
        String out = EMPTY_BODY_ID.matcher(xhtml).replaceAll("$1");
        out = INVALID_BODY_ID.matcher(out).replaceAll("$1 id=\"yolk_$2\"");
        // Deduplicate repeated id="..." attributes within the same document
        Matcher m = ID_ATTR.matcher(out);
        Set<String> seen = new HashSet<>();
        StringBuffer sb = new StringBuffer();
        int dupSeq = 1;
        while (m.find()) {
            String id = m.group(1);
            if (!seen.add(id)) {
                String replacement = "id=\"" + id + "_dup" + (dupSeq++) + "\"";
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private record ImgCleanResult(String html, int removedCount) {}

    private ImgCleanResult removeBrokenImages(String xhtml, String docPath, Set<String> archivePathsLower) {
        int lastSlash = docPath.lastIndexOf('/');
        String baseDir = lastSlash >= 0 ? docPath.substring(0, lastSlash + 1) : "";
        Matcher m = IMG_TAG.matcher(xhtml);
        StringBuffer sb = new StringBuffer();
        int removed = 0;
        while (m.find()) {
            String tag = m.group(0);
            Matcher sm = SRC_ATTR.matcher(tag);
            boolean broken = false;
            if (!sm.find()) {
                broken = true;
            } else {
                String src = sm.group(1).trim();
                if (src.isEmpty()) {
                    broken = true;
                } else if (!src.startsWith("data:") && !src.startsWith("http://") && !src.startsWith("https://")) {
                    int q = src.indexOf('?');
                    if (q >= 0) src = src.substring(0, q);
                    int h = src.indexOf('#');
                    if (h >= 0) src = src.substring(0, h);
                    String resolved = resolveRelativeZipPath(baseDir, src).toLowerCase(Locale.ROOT);
                    if (!archivePathsLower.contains(resolved)) {
                        broken = true;
                    }
                }
            }
            if (broken) {
                removed++;
                m.appendReplacement(sb, "");
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(tag));
            }
        }
        m.appendTail(sb);
        return new ImgCleanResult(sb.toString(), removed);
    }

    private String resolveRelativeZipPath(String baseDir, String relative) {
        String combined = relative.startsWith("/") ? relative.substring(1) : baseDir + relative;
        String[] parts = combined.replace('\\', '/').split("/");
        List<String> stack = new ArrayList<>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!stack.isEmpty()) stack.removeLast();
            } else {
                stack.add(p);
            }
        }
        return String.join("/", stack);
    }

    private String stripJavaScript(String xhtml) {
        String out = SCRIPT_TAG.matcher(xhtml).replaceAll("");
        return INLINE_JS_HANDLER.matcher(out).replaceAll("");
    }

    private String deduplicateRootfiles(String xml) {
        Matcher m = ROOTFILE_TAG.matcher(xml);
        Set<String> seen = new HashSet<>();
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String tag = m.group(0);
            String key = tag.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
            if (!seen.add(key)) {
                m.appendReplacement(sb, "");
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(tag));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String cleaned = raw.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        if (LANGUAGE_MAP.containsKey(cleaned)) {
            return LANGUAGE_MAP.get(cleaned);
        }
        String primary = cleaned.contains("-") ? cleaned.substring(0, cleaned.indexOf('-')) : cleaned;
        if (LANGUAGE_MAP.containsKey(primary)) {
            return LANGUAGE_MAP.get(primary);
        }
        if (primary.length() == 2 && primary.chars().allMatch(Character::isLetter)) {
            return primary;
        }
        return "en";
    }

    private boolean isFontFile(String lower) {
        return lower.endsWith(".ttf") || lower.endsWith(".otf") || lower.endsWith(".woff") || lower.endsWith(".woff2");
    }

    private String normalizeZipEntryName(String name) {
        String s = name.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
