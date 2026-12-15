package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.CustomFonts;
import eu.pajonti.yolk.jooq.tables.records.CustomFontsRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Per-user custom reader typography upload (.ttf/.otf/.woff/.woff2, <= 5 MiB, max 10/user) (REQ-09-01).
 */
@RestController
@RequestMapping("/api/v1/fonts")
public class CustomFontController {

    private static final long MAX_FONT_BYTES = 5L * 1024 * 1024;
    private static final int MAX_FONTS_PER_USER = 10;
    private static final Map<String, String> ALLOWED_EXTS = Map.of(
            "ttf", "font/ttf",
            "otf", "font/otf",
            "woff", "font/woff",
            "woff2", "font/woff2"
    );

    public record CustomFontView(
            String id,
            String familyName,
            String fileName,
            String mimeType,
            long sizeBytes,
            String createdAt
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final YolkProperties properties;

    public CustomFontController(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            YolkProperties properties
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.properties = properties;
    }

    @GetMapping
    public List<CustomFontView> listFonts() {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return readDsl.selectFrom(CustomFonts.CUSTOM_FONTS)
                .where(CustomFonts.CUSTOM_FONTS.USER_ID.eq(principal.userId()))
                .orderBy(CustomFonts.CUSTOM_FONTS.FAMILY_NAME.asc())
                .fetch(CustomFontController::toView);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public CustomFontView uploadFont(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "familyName", required = false) String familyName
    ) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty font file");
        }
        if (file.getSize() > MAX_FONT_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Font exceeds 5 MiB limit");
        }

        Long existing = writeDsl.selectCount().from(CustomFonts.CUSTOM_FONTS)
                .where(CustomFonts.CUSTOM_FONTS.USER_ID.eq(principal.userId()))
                .fetchOne(0, Long.class);
        if (existing != null && existing >= MAX_FONTS_PER_USER) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Maximum 10 custom fonts per user reached");
        }

        String origName = file.getOriginalFilename() == null ? "font.ttf" : Path.of(file.getOriginalFilename()).getFileName().toString();
        int dot = origName.lastIndexOf('.');
        String ext = dot > 0 ? origName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String mime = ALLOWED_EXTS.get(ext);
        if (mime == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Allowed font formats: .ttf, .otf, .woff, .woff2");
        }

        String id = UUID.randomUUID().toString();
        String fam = (familyName != null && !familyName.isBlank())
                ? familyName.trim()
                : (dot > 0 ? origName.substring(0, dot) : origName);
        fam = fam.replaceAll("[\"';{}<>\\\\]", "").trim();
        if (fam.isEmpty()) fam = "CustomFont";

        Path userDir = properties.configPath().resolve("fonts").resolve(principal.userId());
        Files.createDirectories(userDir);
        Path target = userDir.resolve(id + "." + ext);
        byte[] bytes = file.getBytes();
        Files.write(target, bytes);

        String now = Instant.now().toString();
        writeDsl.insertInto(CustomFonts.CUSTOM_FONTS)
                .set(CustomFonts.CUSTOM_FONTS.ID, id)
                .set(CustomFonts.CUSTOM_FONTS.USER_ID, principal.userId())
                .set(CustomFonts.CUSTOM_FONTS.FAMILY_NAME, fam)
                .set(CustomFonts.CUSTOM_FONTS.FILE_NAME, origName)
                .set(CustomFonts.CUSTOM_FONTS.STORED_PATH, target.toAbsolutePath().toString())
                .set(CustomFonts.CUSTOM_FONTS.MIME_TYPE, mime)
                .set(CustomFonts.CUSTOM_FONTS.SIZE_BYTES, (long) bytes.length)
                .set(CustomFonts.CUSTOM_FONTS.CREATED_AT, now)
                .execute();

        return new CustomFontView(id, fam, origName, mime, bytes.length, now);
    }

    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> streamFont(@PathVariable String id) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        CustomFontsRecord rec = readDsl.selectFrom(CustomFonts.CUSTOM_FONTS)
                .where(CustomFonts.CUSTOM_FONTS.ID.eq(id)
                        .and(CustomFonts.CUSTOM_FONTS.USER_ID.eq(principal.userId())))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Font not found");
        }
        Path p = Path.of(rec.getStoredPath());
        if (!Files.isRegularFile(p)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Font file missing");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(rec.getMimeType()))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable())
                .body(new FileSystemResource(p));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void deleteFont(@PathVariable String id) throws IOException {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        CustomFontsRecord rec = writeDsl.selectFrom(CustomFonts.CUSTOM_FONTS)
                .where(CustomFonts.CUSTOM_FONTS.ID.eq(id)
                        .and(CustomFonts.CUSTOM_FONTS.USER_ID.eq(principal.userId())))
                .fetchOne();
        if (rec == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Font not found");
        }
        writeDsl.deleteFrom(CustomFonts.CUSTOM_FONTS).where(CustomFonts.CUSTOM_FONTS.ID.eq(id)).execute();
        Files.deleteIfExists(Path.of(rec.getStoredPath()));
    }

    private static CustomFontView toView(CustomFontsRecord r) {
        return new CustomFontView(r.getId(), r.getFamilyName(), r.getFileName(), r.getMimeType(), r.getSizeBytes(), r.getCreatedAt());
    }
}
