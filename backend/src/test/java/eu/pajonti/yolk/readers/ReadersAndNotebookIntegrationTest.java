package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.ConsumptionSessions;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.security.SessionService;
import jakarta.servlet.http.Cookie;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ReadersAndNotebookIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    LibraryService libraryService;

    @Autowired
    LibraryScannerService scannerService;

    @Autowired
    @Qualifier("readDsl")
    DSLContext readDsl;

    @Test
    void streamsEpubCbxPdfSavesHardlinkSafePdfEnforcesCoopCoepTracksProgressAndExportsNotebook() throws Exception {
        // 1. Setup root user & obtain auth cookies
        MvcResult setupRes = mvc.perform(post("/api/v1/setup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"readeradmin","displayName":"Reader Admin","email":"reader@yolk.local","password":"SuperSecurePassword1!"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Cookie sessionCookie = extractCookie(setupRes, SessionService.COOKIE_SESSION);
        Cookie csrfCookie = extractCookie(setupRes, SessionService.COOKIE_CSRF);

        // 2. Verify COOP/COEP headers strictly isolated to /pdf-reader-frame
        mvc.perform(get("/pdf-reader-frame"))
                .andExpect(header().string("Cross-Origin-Opener-Policy", "same-origin"))
                .andExpect(header().string("Cross-Origin-Embedder-Policy", "credentialless"))
                .andExpect(header().string("X-Frame-Options", "SAMEORIGIN"))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("'wasm-unsafe-eval'")));

        mvc.perform(get("/catalog"))
                .andExpect(header().doesNotExist("Cross-Origin-Opener-Policy"))
                .andExpect(header().doesNotExist("Cross-Origin-Embedder-Policy"))
                .andExpect(header().string("X-Frame-Options", "DENY"));

        // 3. Create fixtures: EPUB, CBZ (portrait + panoramic + ComicInfo Manga RTL), PDF with BitTorrent hardlink sibling
        Path libDir = Files.createDirectories(tempRoot.resolve("media-lib"));
        Path torrentSeedDir = Files.createDirectories(tempRoot.resolve("downloads"));

        writeEpub(libDir.resolve("book.epub"));
        writeCbz(libDir.resolve("manga.cbz"));

        Path pdfFile = libDir.resolve("manual.pdf");
        byte[] originalPdfBytes = createMinimalPdfBytes(1);
        Files.write(pdfFile, originalPdfBytes);
        Path torrentSibling = torrentSeedDir.resolve("manual.pdf");
        Files.createLink(torrentSibling, pdfFile);

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Mixed Readers", "MIXED", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, false, null, null, List.of(), List.of(), List.of(),
                List.of(new LibraryService.CreateRootInput(libDir.toAbsolutePath().toString(), "ANY", true)),
                List.of()
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        var epubRec = readDsl.selectFrom(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.FILE_TYPE.eq("EPUB")).fetchOne();
        var cbzRec = readDsl.selectFrom(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.FILE_TYPE.eq("CBZ")).fetchOne();
        var pdfRec = readDsl.selectFrom(MediaFiles.MEDIA_FILES).where(MediaFiles.MEDIA_FILES.FILE_TYPE.eq("PDF")).fetchOne();
        assertThat(epubRec).isNotNull();
        assertThat(cbzRec).isNotNull();
        assertThat(pdfRec).isNotNull();

        // 4. EPUB streaming: info + chapter resource + path traversal rejection
        mvc.perform(get("/api/v1/reader/epub/{id}/info", epubRec.getId()).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.opfPath").value("OEBPS/content.opf"))
                .andExpect(jsonPath("$.spine[0]").value("ch1"));

        mvc.perform(get("/api/v1/reader/epub/{id}/file/OEBPS/ch1.xhtml", epubRec.getId()).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString()).contains("Bonjour Yolk"));

        // Direct sanitize unit assertion + endpoint check
        assertThat(EpubStreamingController.sanitizeZipEntryPath("/OEBPS/ch1.xhtml")).isEqualTo("OEBPS/ch1.xhtml");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> EpubStreamingController.sanitizeZipEntryPath("../secret"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        // 5. CBX streaming: manifest dimensions + panoramic detection + page image
        mvc.perform(get("/api/v1/reader/cbx/{id}/manifest", cbzRec.getId()).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pageCount").value(2))
                .andExpect(jsonPath("$.manga").value(true))
                .andExpect(jsonPath("$.readingDirection").value("RTL"))
                .andExpect(jsonPath("$.pages[0].width").value(120))
                .andExpect(jsonPath("$.pages[0].height").value(200))
                .andExpect(jsonPath("$.pages[0].panoramic").value(false))
                .andExpect(jsonPath("$.pages[1].width").value(400))
                .andExpect(jsonPath("$.pages[1].height").value(200))
                .andExpect(jsonPath("$.pages[1].panoramic").value(true));

        MvcResult page0 = mvc.perform(get("/api/v1/reader/cbx/{id}/page/0", cbzRec.getId()).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"))
                .andReturn();
        assertThat(page0.getResponse().getContentAsByteArray()).hasSizeGreaterThan(50);

        // 6. PDF Byte-Range (206) + hardlink-safe annotated PDF save-back (PUT)
        MvcResult rangeRes = mvc.perform(get("/api/v1/reader/pdf/{id}", pdfRec.getId())
                        .header("Range", "bytes=0-7")
                        .cookie(sessionCookie))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andReturn();
        assertThat(new String(rangeRes.getResponse().getContentAsByteArray(), StandardCharsets.US_ASCII)).startsWith("%PDF-");

        byte[] annotatedPdf = createMinimalPdfBytes(2);
        mvc.perform(put("/api/v1/reader/pdf/{id}", pdfRec.getId())
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_PDF)
                        .content(annotatedPdf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.brokeHardlink").value(true))
                .andExpect(jsonPath("$.sizeBytes").value(annotatedPdf.length));

        // Hardlink safety verified: library file updated, torrent seed untouched!
        assertThat(Files.readAllBytes(pdfFile)).isEqualTo(annotatedPdf);
        assertThat(Files.readAllBytes(torrentSibling)).isEqualTo(originalPdfBytes);

        // 7. Custom Font upload, stream and delete
        MockMultipartFile fontFile = new MockMultipartFile("file", "Literata.woff2", "font/woff2", "wOF2dummyfontbytes".getBytes(StandardCharsets.UTF_8));
        MvcResult fontRes = mvc.perform(multipart("/api/v1/fonts")
                        .file(fontFile)
                        .param("familyName", "Literata")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.familyName").value("Literata"))
                .andReturn();
        String fontId = objectMapper.readTree(fontRes.getResponse().getContentAsString()).path("id").asText();

        mvc.perform(get("/api/v1/fonts/{id}/file", fontId).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "font/woff2"));

        mvc.perform(delete("/api/v1/fonts/{id}", fontId)
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isNoContent());

        // 8. Progress tracking (9 statuses, file sync, auto-READ at >=98%, consumption session logging, reader preferences)
        mvc.perform(put("/api/v1/files/{id}/progress", epubRec.getId())
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"positionData":"epubcfi(/6/2!/4/2/1:0)","progressPercent":42.5,"sessionDurationSeconds":180,"deviceName":"Firefox"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readStatus").value("READING"))
                .andExpect(jsonPath("$.progressPercent").value(42.5));

        mvc.perform(put("/api/v1/files/{id}/progress", epubRec.getId())
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"positionData":"epubcfi(/6/2!/4/9/1:0)","progressPercent":99.0,"sessionDurationSeconds":120}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readStatus").value("READ"))
                .andExpect(jsonPath("$.dateFinished").isNotEmpty());

        Long sessionCount = readDsl.selectCount().from(ConsumptionSessions.CONSUMPTION_SESSIONS).fetchOne(0, Long.class);
        assertThat(sessionCount).isEqualTo(2L);

        mvc.perform(put("/api/v1/reader-preferences")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"readerKind":"EBOOK","scopeType":"GLOBAL","prefsJson":"{\\"theme\\":\\"sepia\\",\\"fontSize\\":19}"}
                                """))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/reader-preferences?readerKind=EBOOK").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectivePrefsJson").value("{\"theme\":\"sepia\",\"fontSize\":19}"));

        // 9. Unified Notebook CRUD + Markdown & JSON export
        MvcResult nbRes = mvc.perform(post("/api/v1/notebook")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workId": "%s",
                                  "mediaFileId": "%s",
                                  "entryType": "HIGHLIGHT",
                                  "anchorType": "CFI",
                                  "anchorValue": "epubcfi(/6/2!/4/2/1:0)",
                                  "selectedText": "Bonjour Yolk",
                                  "noteContent": "Super passage d'ouverture",
                                  "color": "emerald",
                                  "chapterTitle": "Chapitre 1"
                                }
                                """.formatted(epubRec.getWorkId(), epubRec.getId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1))
                .andReturn();
        String noteId = objectMapper.readTree(nbRes.getResponse().getContentAsString()).path("id").asText();

        mvc.perform(patch("/api/v1/notebook/{id}", noteId)
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"noteContent":"Note révisée","color":"blue"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.color").value("blue"));

        MvcResult mdExport = mvc.perform(get("/api/v1/notebook/export?format=markdown").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(mdExport.getResponse().getContentAsString())
                .contains("# Yolk Reading Notebook")
                .contains("Bonjour Yolk")
                .contains("Note révisée");

        MvcResult jsonExport = mvc.perform(get("/api/v1/notebook/export?format=json").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode exportedArr = objectMapper.readTree(jsonExport.getResponse().getContentAsString());
        assertThat(exportedArr.isArray()).isTrue();
        assertThat(exportedArr.size()).isEqualTo(1);
    }

    private static Cookie extractCookie(MvcResult res, String name) {
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith(name + "=")) {
                String val = h.substring(name.length() + 1).split(";", 2)[0];
                return new Cookie(name, val);
            }
        }
        throw new AssertionError("Missing Set-Cookie header for " + name);
    }

    private static void writeEpub(Path target) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putZipEntry(zos, "mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8));
            putZipEntry(zos, "META-INF/container.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """.getBytes(StandardCharsets.UTF_8));
            putZipEntry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Guide Yolk</dc:title>
                        <dc:creator>Ada Lovelace</dc:creator>
                      </metadata>
                      <manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                    """.getBytes(StandardCharsets.UTF_8));
            putZipEntry(zos, "OEBPS/ch1.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Bonjour Yolk</p></body></html>".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void writeCbz(Path target) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putZipEntry(zos, "ComicInfo.xml", """
                    <ComicInfo>
                      <Title>Akira Vol. 1</Title>
                      <Manga>YesAndRightToLeft</Manga>
                    </ComicInfo>
                    """.getBytes(StandardCharsets.UTF_8));
            putZipEntry(zos, "page01.png", pngBytes(120, 200, Color.DARK_GRAY));
            putZipEntry(zos, "page02.png", pngBytes(400, 200, Color.BLUE));
        }
    }

    private static byte[] pngBytes(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] createMinimalPdfBytes(int pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage());
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static void putZipEntry(ZipOutputStream zos, String name, byte[] bytes) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(bytes);
        zos.closeEntry();
    }
}
