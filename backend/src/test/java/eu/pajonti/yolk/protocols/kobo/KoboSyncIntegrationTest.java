package eu.pajonti.yolk.protocols.kobo;

import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.protocols.bridge.TriplePositionBridgeService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import eu.pajonti.yolk.shelves.ShelfService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class KoboSyncIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> tempDir.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> tempDir.resolve("books").toString());
        r.add("yolk.ingest-dir", () -> tempDir.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> tempDir.resolve("downloads").toString());
    }

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired ShelfService shelfService;
    @Autowired MagicShelfService magicShelfService;
    @Autowired KoboSyncService koboSyncService;
    @Autowired TriplePositionBridgeService positionBridge;
    @Autowired ObjectMapper objectMapper;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    @Test
    void fullKoboSyncOfflineKepubCbxMagicShelfTwoWayDeleteAndAnnotations() throws Exception {
        // 1. Setup users (ROOT + REQUESTER) and scan sample EPUB + CBZ
        var admin = userService.createRootUser("koboadmin", "Kobo Admin", "kobo@yolk.local", "KoboAdmin12345!");
        var reqUser = userService.createUser("koboreq", "Requester", "req@yolk.local", "Requester12345!", RolePreset.REQUESTER, null, "LOCAL", null, null);
        YolkPrincipal adminP = userService.toPrincipal(userService.findRecordById(admin.id()).orElseThrow(), null, YolkPrincipal.AuthSource.COOKIE);
        YolkPrincipal reqP = userService.toPrincipal(userService.findRecordById(reqUser.id()).orElseThrow(), null, YolkPrincipal.AuthSource.COOKIE);

        Path booksRoot = tempDir.resolve("books");
        Files.createDirectories(booksRoot);
        createSampleEpub(booksRoot.resolve("Dune - Frank Herbert.epub"), "Dune", "Frank Herbert");
        createSampleCbz(booksRoot.resolve("Akira Vol 1.cbz"));

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Kobo Lib", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(booksRoot.toString(), "EBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        String epubWorkId = readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(Works.WORKS.TITLE.eq("Dune")).fetchOneInto(String.class);
        String cbzWorkId = readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(Works.WORKS.TITLE.like("%Akira%")).fetchOneInto(String.class);
        assertThat(epubWorkId).isNotBlank();
        assertThat(cbzWorkId).isNotBlank();

        // 2. REQUESTER cannot access Kobo settings (403)
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> koboSyncService.getOrCreateSettings(reqP));

        // 3. Default Kobo settings -> 100% offline (proxyEnabled = false)
        var settings = koboSyncService.getOrCreateSettings(adminP);
        assertThat(settings.proxyEnabled()).isFalse();
        assertThat(settings.convertToKepub()).isTrue();
        assertThat(settings.convertCbxToKepub()).isTrue();
        String token = settings.token();

        // 4. Invalid token -> 401
        mockMvc.perform(get("/api/kobo/invalid-token-xyz/v1/initialization"))
                .andExpect(status().isUnauthorized());

        // 5. Offline initialization & device auth stubs
        mockMvc.perform(get("/api/kobo/" + token + "/v1/initialization"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.Resources.library_sync").value(org.hamcrest.Matchers.containsString("/api/kobo/" + token + "/v1/library/sync")));

        mockMvc.perform(post("/api/kobo/" + token + "/v1/auth/device")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.TokenType").value("Bearer"));

        // 6. Create Kobo-synced standard shelf (for Dune) & Kobo-synced Magic Shelf (matching Akira)
        var shelf = shelfService.create(adminP, new ShelfService.UpsertShelfInput("On My Kobo", null, "bookmark", false, true, true));
        shelfService.addWork(adminP, shelf.id(), epubWorkId);

        String magicFilter = "{\"op\":\"AND\",\"rules\":[{\"field\":\"title\",\"operator\":\"contains\",\"value\":\"Akira\"}]}";
        magicShelfService.create(adminP, new MagicShelfService.UpsertMagicShelfInput("Kobo Manga", null, "sparkles", false, magicFilter, true, true));

        // 7. First /v1/library/sync -> emits both Dune (standard shelf) & Akira (magic shelf) + NewTag
        var sync1 = mockMvc.perform(get("/api/kobo/" + token + "/v1/library/sync"))
                .andExpect(status().isOk())
                .andExpect(header().exists("x-kobo-synctoken"))
                .andExpect(header().string("x-kobo-sync", "done"))
                .andReturn();
        String syncToken1 = sync1.getResponse().getHeader("x-kobo-synctoken");
        JsonNode arr1 = objectMapper.readTree(sync1.getResponse().getContentAsString());
        assertThat(arr1.toString()).contains(epubWorkId, cbzWorkId, "On My Kobo", "Kobo Manga", "KEPUB");

        // 8. Download Dune as KEPUB -> contains koboSpan & builds persistent kobo_span_maps
        byte[] kepubBytes = mockMvc.perform(get("/api/kobo/" + token + "/v1/library/" + epubWorkId + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Yolk-Kepub-Converted", "true"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(zipContainsText(kepubBytes, "koboSpan")).isTrue();
        assertThat(readDsl.fetchCount(KoboSpanMaps.KOBO_SPAN_MAPS)).isGreaterThanOrEqualTo(1);

        // 9. Download Akira CBZ as Fixed-Layout KEPUB
        byte[] cbzKepubBytes = mockMvc.perform(get("/api/kobo/" + token + "/v1/library/" + cbzWorkId + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Yolk-Kepub-Converted", "true"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(zipContainsText(cbzKepubBytes, "pre-paginated")).isTrue();

        // 10. PUT /v1/library/{workId}/state -> bridges KoboSpan -> CFI + XPointer
        String statePayload = """
                {
                  "ReadingStates": [{
                    "EntitlementId": "%s",
                    "CurrentBookmark": {
                      "ProgressPercent": 52.0,
                      "ContentSourceProgressPercent": 40.0,
                      "Location": { "Source": "OEBPS/ch2.xhtml", "Type": "KoboSpan", "Value": "kobo.2.1" }
                    },
                    "StatusInfo": { "Status": "Reading" }
                  }]
                }
                """.formatted(epubWorkId);
        mockMvc.perform(put("/api/kobo/" + token + "/v1/library/" + epubWorkId + "/state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(statePayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.RequestResult").value("Success"));

        var mf = positionBridge.findPrimaryReadableFile(epubWorkId);
        var norm = positionBridge.readNormalizedForFile(adminP, mf).orElseThrow();
        assertThat(norm.cfi()).startsWith("epubcfi(/6/");
        assertThat(norm.koreaderXPointer()).contains("/body/DocFragment[");
        assertThat(norm.readStatus()).isEqualTo("READING");

        // 11. Rating + v3 Annotations -> Notebook entries
        mockMvc.perform(post("/api/kobo/" + token + "/v1/library/" + epubWorkId + "/rating")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"Rating\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.Rating").value(5));

        String annPayload = """
                {
                  "updatedAnnotations": [{
                    "id": "kobo-ann-001",
                    "highlightedText": "Fear is the mind-killer.",
                    "noteText": "Key litany",
                    "color": "yellow",
                    "location": { "source": "OEBPS/ch2.xhtml", "span": "kobo.2.1" }
                  }]
                }
                """;
        mockMvc.perform(patch("/api/kobo/" + token + "/v3/content/" + epubWorkId + "/annotations")
                        .contentType(MediaType.APPLICATION_JSON).content(annPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.upserted").value(1));

        var noteRow = readDsl.selectFrom(NotebookEntries.NOTEBOOK_ENTRIES)
                .where(NotebookEntries.NOTEBOOK_ENTRIES.KOBO_ANNOTATION_ID.eq("kobo-ann-001")).fetchOne();
        assertThat(noteRow).isNotNull();
        assertThat(noteRow.getSelectedText()).isEqualTo("Fear is the mind-killer.");
        assertThat(noteRow.getAnchorValue()).startsWith("epubcfi(");

        // 12. 2-way delete: remove Dune from Kobo shelf -> logs shelf_archives & next sync emits IsRemoved=true
        shelfService.removeWork(adminP, shelf.id(), epubWorkId);
        assertThat(readDsl.fetchCount(ShelfArchives.SHELF_ARCHIVES)).isGreaterThanOrEqualTo(1);

        var sync2 = mockMvc.perform(get("/api/kobo/" + token + "/v1/library/sync")
                        .header("x-kobo-synctoken", syncToken1))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(sync2.getResponse().getContentAsString()).contains("\"IsRemoved\":true");

        // 13. Rotate token -> old token immediately rejected 401
        var rotated = koboSyncService.rotateToken(adminP);
        assertThat(rotated.token()).isNotEqualTo(token);
        mockMvc.perform(get("/api/kobo/" + token + "/v1/initialization"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/kobo/" + rotated.token() + "/v1/initialization"))
                .andExpect(status().isOk());
    }

    private static boolean zipContainsText(byte[] zipBytes, String needle) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String content = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                if (content.contains(needle)) return true;
            }
        }
        return false;
    }

    private static void createSampleEpub(Path target, String title, String author) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putEntry(zos, "mimetype", "application/epub+zip");
            putEntry(zos, "META-INF/container.xml", """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);
            putEntry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
                    </package>
                    """.formatted(title, author));
            putEntry(zos, "OEBPS/ch1.xhtml", "<html><body><h1>Chapter 1</h1><p>A beginning is the time for taking the most delicate care.</p><p>Second paragraph on Arrakis.</p></body></html>");
            putEntry(zos, "OEBPS/ch2.xhtml", "<html><body><h1>Chapter 2</h1><p>I must not fear. Fear is the mind-killer.</p><p>Where the fear has gone there will be nothing.</p></body></html>");
        }
    }

    private static void createSampleCbz(Path target) throws IOException {
        BufferedImage img = new BufferedImage(120, 180, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(Color.DARK_GRAY);
        g.fillRect(0, 0, 120, 180);
        g.dispose();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            zos.putNextEntry(new ZipEntry("001.png"));
            zos.write(png.toByteArray());
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("002.png"));
            zos.write(png.toByteArray());
            zos.closeEntry();
        }
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
